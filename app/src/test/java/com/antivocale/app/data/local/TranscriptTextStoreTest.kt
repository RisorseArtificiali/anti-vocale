package com.antivocale.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.antivocale.app.data.BackupHistoryCodec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TASK-1122 (GH #190) increment 1's gate: the reader law (torn states
 * degrade, never crash, never double text), the landing (inline below
 * threshold, spill above, disk-full fallback), the deleted-stays-deleted
 * column-scoped close, and the backup codec's spill round-trip over the
 * seam. The six-scenario matrix's a/b/e arms live in
 * [AppDatabaseMigrationTest] (schema fixtures) and the later increments'
 * device batteries.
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

    private fun terminal(result: String, inParts: Boolean = false) = RunTerminalColumns(
        status = "SUCCESS", result = result, resultInParts = inParts, durationMs = 1L,
        errorMessage = null, isPartial = false, failedChunkCount = 0, rawTranscript = null,
        summary = null, summarySkipReason = null, segments = null, processingContext = null,
        firstPassTranscript = null, detectedLanguage = null, languagePin = null)

    // ---- the landing ----

    @Test
    fun `a sub-threshold landing writes no parts rows`() = runBlocking {
        insertRow("t-inline")
        store.withLandedText("t-inline", "short transcript") { resultColumn, inParts ->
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
        val text = "P".repeat(TranscriptTextStore.SPILL_THRESHOLD_CHARS + 25_000)
        store.withLandedText("t-spill", text) { resultColumn, inParts ->
            logDao.updateRunTerminal("t-spill", terminal(resultColumn, inParts)) > 0
        }
        val meta = logDao.getResultMetaByTaskId("t-spill")!!
        assertTrue("the flag lands last, inside the same transaction", meta.resultInParts)
        assertEquals(TranscriptTextStore.SPILL_THRESHOLD_CHARS, meta.result.length)
        assertEquals("25k of remainder = one part", 1, partsDao.countByTaskId("t-spill"))
        assertEquals(text, store.fullTextOf("t-spill"))
    }

    @Test
    fun `a re-landing over a spilled row replaces its parts`() = runBlocking {
        insertRow("t-reland")
        val first = "A".repeat(TranscriptTextStore.SPILL_THRESHOLD_CHARS + 150_000)
        store.withLandedText("t-reland", first) { c, f -> logDao.updateRunTerminal("t-reland", terminal(c, f)) > 0 }
        val second = "B".repeat(TranscriptTextStore.SPILL_THRESHOLD_CHARS + 50_000)
        store.withLandedText("t-reland", second) { c, f -> logDao.updateRunTerminal("t-reland", terminal(c, f)) > 0 }
        assertEquals("the two old parts are replaced by the one the new text needs",
            1, partsDao.countByTaskId("t-reland"))
        assertEquals(second, store.fullTextOf("t-reland"))
    }

    @Test
    fun `a spill landing on a deleted taskId writes zero parts rows`() = runBlocking {
        // The enqueued close racing a user delete: no row exists when the
        // landing runs. The just-written parts must not outlive the
        // transaction (review finding: no row, no parts).
        val text = "G".repeat(TranscriptTextStore.SPILL_THRESHOLD_CHARS + 5_000)
        store.withLandedText("t-deleted", text) { c, f ->
            logDao.updateRunTerminal("t-deleted", terminal(c, f)) > 0
        }
        assertEquals("the spill transaction leaves no parts for a row that does not exist",
            0, partsDao.countByTaskId("t-deleted"))
        assertEquals("deleted stays deleted", null, logDao.getResultMetaByTaskId("t-deleted"))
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
        val text = "F".repeat(TranscriptTextStore.SPILL_THRESHOLD_CHARS + 10_000)
        storeWithFailure.withLandedText("t-full", text) { resultColumn, inParts ->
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

    // ---- scenario (c): torn states, the reader law ----

    private fun tornRow(taskId: String, prefix: String, flag: Boolean, parts: List<TranscriptPartEntity>) = runBlocking {
        insertRow(taskId)
        logDao.updateRunTerminal(taskId, terminal(prefix, flag))
        if (parts.isNotEmpty()) partsDao.insertAll(parts)
    }

    @Test
    fun `parts without the flag are invisible`() = runBlocking {
        tornRow("t-torn-1", "inline whole text", flag = false, parts = listOf(
            TranscriptPartEntity("t-torn-1", 0, "ghost slice")))
        assertEquals("inline whole text", store.fullTextOf("t-torn-1"))
        assertEquals("and lazily deleted", 0, partsDao.countByTaskId("t-torn-1"))
    }

    @Test
    fun `the flag without parts degrades to the prefix, surfaced`() = runBlocking {
        val prefix = "P".repeat(TranscriptTextStore.SPILL_THRESHOLD_CHARS)
        tornRow("t-torn-2", prefix, flag = true, parts = emptyList())
        assertEquals("no crash, no doubled text: exactly the prefix",
            prefix, store.fullTextOf("t-torn-2"))
    }

    @Test
    fun `a short middle part degrades to the prefix`() = runBlocking {
        val prefix = "P".repeat(TranscriptTextStore.SPILL_THRESHOLD_CHARS)
        tornRow("t-torn-3", prefix, flag = true, parts = listOf(
            TranscriptPartEntity("t-torn-3", 0, "x".repeat(TranscriptTextStore.PART_CHARS)),
            TranscriptPartEntity("t-torn-3", 1, "torn short"),
            TranscriptPartEntity("t-torn-3", 2, "y".repeat(10))))
        assertEquals(prefix, store.fullTextOf("t-torn-3"))
    }

    @Test
    fun `an index gap degrades to the prefix`() = runBlocking {
        val prefix = "P".repeat(TranscriptTextStore.SPILL_THRESHOLD_CHARS)
        tornRow("t-torn-4", prefix, flag = true, parts = listOf(
            TranscriptPartEntity("t-torn-4", 0, "x".repeat(TranscriptTextStore.PART_CHARS)),
            TranscriptPartEntity("t-torn-4", 2, "the writer never skips an index")))
        assertEquals(prefix, store.fullTextOf("t-torn-4"))
    }

    @Test
    fun `the observed flow reassembles a spilled row`() = runBlocking {
        insertRow("t-flow")
        val text = "W".repeat(TranscriptTextStore.SPILL_THRESHOLD_CHARS + 5_000)
        store.withLandedText("t-flow", text) { c, f -> logDao.updateRunTerminal("t-flow", terminal(c, f)) > 0 }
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
        store.withLandedText("t-del", "K".repeat(TranscriptTextStore.SPILL_THRESHOLD_CHARS + 5_000)) { c, f ->
            logDao.updateRunTerminal("t-del", terminal(c, f)) > 0
        }
        assertEquals(1, partsDao.countByTaskId("t-del"))
        assertEquals(1, logDao.deleteByIdWithParts("id-t-del"))
        assertEquals("the row's parts do not outlive it", 0, partsDao.countByTaskId("t-del"))
        assertEquals(null, logDao.getResultMetaByTaskId("t-del"))
    }

    // ---- the codec: export through the seam, import with the spill ----

    @Test
    fun `the archive carries the assembled full text and never the storage flag`() = runBlocking {
        insertRow("t-codec")
        val text = "C".repeat(TranscriptTextStore.SPILL_THRESHOLD_CHARS + 5_000)
        store.withLandedText("t-codec", text) { c, f -> logDao.updateRunTerminal("t-codec", terminal(c, f)) > 0 }
        val lean = logDao.pageExportLean(Long.MAX_VALUE, 10).single()
        val json = BackupHistoryCodec.rowToJson(lean, store.fullTextOf("t-codec"))
        assertEquals("the assembled text, byte-for-byte", text, json.getString("result"))
        assertFalse("the storage-shape flag is not archive data", json.has("resultInParts"))
    }

    @Test
    fun `a 40-part row round-trips byte-for-byte through archive import`() = runBlocking {
        // 1M prefix + 40 full parts + a short tail: 41 parts stored, the
        // TASK-913 rule generalized to the spill shape.
        val text = "R".repeat(
            TranscriptTextStore.SPILL_THRESHOLD_CHARS +
                40 * TranscriptTextStore.PART_CHARS + 1_234)
        val exported = BackupHistoryCodec.rowToJson(
            LogEntity(id = "x", timestamp = 1L, taskId = "t-import", type = "AUDIO",
                status = "SUCCESS", result = text),
            text)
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

    // ---- scenario (f): a torn backup's import lands and obeys the law ----

    @Test
    fun `an archive built from a torn state imports to a row that obeys the reader law`() = runBlocking {
        // Torn on the SOURCE device: flag set, and a short NON-LAST part
        // (a single short part alone is the writer's legal last-part
        // shape; the torn signature is a short part with more after it).
        // The export's fullTextOf degrades to the prefix, and that honest
        // text is what the archive carries; the import lands it as a
        // plain inline row.
        val prefix = "D".repeat(TranscriptTextStore.SPILL_THRESHOLD_CHARS)
        tornRow("t-f", prefix, flag = true, parts = listOf(
            TranscriptPartEntity("t-f", 0, "torn slice"),
            TranscriptPartEntity("t-f", 1, "x".repeat(TranscriptTextStore.PART_CHARS))))
        val json = BackupHistoryCodec.rowToJson(
            logDao.getResultMetaByTaskId("t-f").let {
                LogEntity(id = "id-t-f", timestamp = 1L, taskId = "t-f", type = "AUDIO",
                    status = "SUCCESS", result = it!!.result)
            },
            store.fullTextOf("t-f"))
        assertEquals("the torn export carries the degraded prefix", prefix, json.getString("result"))
        store.importRows(listOf(BackupHistoryCodec.rowFromJson(json)))
        val landed = logDao.getResultMetaByTaskId("t-f")!!
        assertFalse(landed.resultInParts)
        assertEquals("the row still lands and reads whole", prefix, store.fullTextOf("t-f"))
    }
}
