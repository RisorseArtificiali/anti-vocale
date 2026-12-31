package com.antivocale.app.testing

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.antivocale.app.data.BackupArchiveCodec
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.local.AppDatabase
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.data.local.TranscriptTextStore
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TASK-1173: the settings-archive backup ops against the REAL production
 * path (a Room in-memory store over the parts seam, the same construction
 * TranscriptTextStoreTest uses), not a mocked store: the round-trip proof
 * is only meaningful if export and import both ride the codecs and the
 * spill-aware merge the Settings flow rides. The error envelopes (missing
 * file, unreadable archive, bad args) pin the arms the Settings flow
 * cannot reach. The null-under-fakes envelope lives in TestSpiOpsTest
 * (the shared-fakes suite).
 */
@RunWith(AndroidJUnit4::class)
class TestSpiBackupOpsTest {

    private lateinit var db: AppDatabase
    private lateinit var logDao: LogDao
    private lateinit var store: TranscriptTextStore
    private lateinit var fake: FakePreferencesManager
    private lateinit var ops: TestSpiOps
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        logDao = db.logDao()
        store = TranscriptTextStore(db, logDao, db.transcriptPartDao())
        fake = FakePreferencesManager()
        // TASK-1175: the async slot is companion state (the receiver
        // rebuilds TestSpiOps per broadcast); the async tests below must
        // not see a previous test's frame.
        TestSpiOps.resetBackupStateForTest()
        ops = TestSpiOps(
            fake, ExternalModelStore(fake), FailLoudExternalImporter,
            appContext = context, transcriptTextStore = store)
    }

    @After
    fun tearDown() {
        try { db.close() } catch (_: Exception) {}
    }

    /** One SUCCESS row with a distinct timestamp (the keyset pager needs
     *  distinct stamps to walk; a short page ends the walk). */
    private fun seedRow(id: String, timestamp: Long, text: String) = runBlocking {
        logDao.insert(BackupArchiveFixtures.row(id, timestamp).copy(result = text))
    }

    private fun exportReply(name: String = "spi-backup.zip"): org.json.JSONObject =
        runBlocking { org.json.JSONObject(ops.handle(TestSpiOps.OP_BACKUP_EXPORT, value = name)) }

    private fun importReply(name: String): org.json.JSONObject =
        runBlocking { org.json.JSONObject(ops.handle(TestSpiOps.OP_BACKUP_IMPORT, value = name)) }

    @Test
    fun `export writes a readable archive with counts and the done outcome`() = runBlocking {
        seedRow("e1", 10L, "first text")
        seedRow("e2", 20L, "second text")
        fake._portableSettings.value = mapOf<String, Any>("auto_copy_enabled" to true)

        val json = exportReply()

        assertEquals("backup_export", json.getString("op"))
        assertEquals("backup_export_done", json.getString("outcome"))
        assertEquals(2, json.getInt("rows"))
        assertEquals(1, json.getInt("settingsKeys"))
        val file = File(json.getString("path"))
        assertEquals(File(context.filesDir, "spi-backup.zip"), file)
        assertTrue("the archive exists and is non-empty", file.length() > 0)
        assertEquals(json.getLong("bytes"), file.length())
        // The archive the Settings flow would have written: readable
        // settings + the two history lines through the real codecs.
        file.inputStream().use { stream ->
            assertEquals(
                mapOf<String, Any>("auto_copy_enabled" to true),
                BackupArchiveCodec.readSettings(stream))
        }
    }

    @Test
    fun `empty-history export reports zero rows and stays a valid archive`() = runBlocking {
        val json = exportReply("spi-empty.zip")

        assertEquals("backup_export_done", json.getString("outcome"))
        assertEquals(0, json.getInt("rows"))
        val file = File(json.getString("path"))
        // A settings-only shape: the history entry exists but reads as
        // zero lines (writeHistoryEntry always writes the entry).
        assertTrue(BackupArchiveFixtures.readHistoryIds(file.readBytes()).first.isEmpty())
    }

    @Test
    fun `import of the just-exported archive restores deleted rows`() = runBlocking {
        seedRow("r1", 100L, "round trip text one")
        seedRow("r2", 200L, "round trip text two")
        val export = exportReply()
        val name = File(export.getString("path")).name
        // The scripted trial's destructive step: the rows are gone.
        logDao.deleteByIdWithParts("r1")
        logDao.deleteByIdWithParts("r2")
        assertNull(logDao.getById("r1"))
        assertNull(logDao.getById("r2"))

        val json = importReply(name)

        assertEquals("backup_import_done", json.getString("outcome"))
        assertEquals(2, json.getInt("imported"))
        assertEquals(0, json.getInt("dropped"))
        // The rows are BACK through the real merge, text and all.
        assertEquals("round trip text one", logDao.getById("r1")!!.result)
        assertEquals("round trip text two", logDao.getById("r2")!!.result)
        assertEquals("round trip text one", store.fullTextOf("task-r1"))
    }

    @Test
    fun `a missing archive answers the error envelope, not the failed outcome`() = runBlocking {
        val json = importReply("nope.zip")

        assertEquals("backup_import", json.getString("op"))
        assertTrue(json.getString("error").contains("no archive at"))
        assertFalse(json.has("outcome"))
        assertTrue("nothing applied", fake._portableSettings.value.isEmpty())
    }

    @Test
    fun `an unreadable archive applies nothing and answers the import-failed outcome`() = runBlocking {
        File(context.filesDir, "garbage.zip").writeBytes("this is not a zip".toByteArray())

        val json = importReply("garbage.zip")

        assertEquals("backup_import_failed", json.getString("outcome"))
        assertTrue("nothing applied for an unreadable archive",
            fake._portableSettings.value.isEmpty())
    }

    @Test
    fun `import counts malformed lines and duplicate taskIds exactly as the Settings flow does`() = runBlocking {
        // A crafted archive (the shared BackupArchiveFixtures builder, the
        // same shape every backup suite crafts): two good rows, one
        // sharing r1's taskId (duplicate-dropped), one malformed line
        // (malformed-dropped).
        val r1 = BackupArchiveFixtures.row("c1", 100L)
        val twin = r1.copy(id = "c2", timestamp = 150L)
        val bytes = BackupArchiveFixtures.archive(
            settings = mapOf<String, Any>("auto_copy_enabled" to true),
            historyLines = listOf(
                BackupArchiveFixtures.lineOf(r1),
                BackupArchiveFixtures.lineOf(twin),
                "{ not json"))
        File(context.filesDir, "crafted.zip").writeBytes(bytes)

        val json = importReply("crafted.zip")

        assertEquals("backup_import_done", json.getString("outcome"))
        assertEquals(1, json.getInt("imported"))
        assertEquals(1, json.getInt("duplicatesDropped"))
        assertEquals(1, json.getInt("malformedDropped"))
        assertEquals(2, json.getInt("dropped"))
        assertEquals("only the first line of the shared taskId lands",
            "c1", logDao.getById("c1")!!.id)
        assertNull(logDao.getById("c2"))
        assertEquals(mapOf<String, Any>("auto_copy_enabled" to true),
            fake._portableSettings.value)
    }

    @Test
    fun `export refuses an existing filename without truncating it`() = runBlocking {
        // The op never truncates a file it did not write (the code-review
        // collision arm): a pre-existing files-dir file must survive the
        // refusal byte-for-byte.
        val existing = File(context.filesDir, "owned.zip")
        existing.writeBytes(byteArrayOf(1, 2, 3))
        seedRow("x1", 10L, "text")

        val json = exportReply("owned.zip")

        assertTrue(json.getString("error").contains("already exists"))
        assertEquals("the existing file survives untouched",
            byteArrayOf(1, 2, 3).toList(), existing.readBytes().toList())
    }

    @Test
    fun `a mid-export failure deletes the partial and leaves no final archive`() = runBlocking {
        // Code-review arm: the delete-on-failure path must be DRIVEN, not
        // assumed. The page walk throws through a delegating LogDao (the
        // TranscriptTextStoreTest seam pattern), mid-archive.
        val throwing = object : LogDao by logDao {
            override suspend fun pageExportLean(
                beforeTimestamp: Long,
                limit: Int,
            ): List<LogEntity> = throw IllegalStateException("boom-page")
        }
        val failStore = TranscriptTextStore(db, throwing, db.transcriptPartDao())
        val failOps = TestSpiOps(
            fake, ExternalModelStore(fake), FailLoudExternalImporter,
            appContext = context, transcriptTextStore = failStore)
        seedRow("f1", 10L, "text")

        val json = org.json.JSONObject(
            runBlocking { failOps.handle(TestSpiOps.OP_BACKUP_EXPORT, value = "fail.zip") })

        assertEquals("backup_export_failed", json.getString("outcome"))
        assertTrue(json.getString("error").contains("boom-page"))
        assertFalse("no final archive exists",
            File(context.filesDir, "fail.zip").exists())
        assertFalse("no partial .tmp is left behind",
            File(context.filesDir, "fail.zip.tmp").exists())
    }

    @Test
    fun `bad arguments answer the error envelope`() = runBlocking {
        for (op in listOf(TestSpiOps.OP_BACKUP_EXPORT, TestSpiOps.OP_BACKUP_IMPORT)) {
            val missing = org.json.JSONObject(runBlocking { ops.handle(op) })
            assertTrue(op, missing.getString("error").contains("archive filename"))

            val traversal = org.json.JSONObject(
                runBlocking { ops.handle(op, value = "../escape.zip") })
            assertTrue(op, traversal.getString("error").contains("single path segment"))
            assertFalse("no file was written outside filesDir",
                File(context.filesDir.parentFile, "escape.zip").exists())
        }
    }

    // ------------------------------------------------------------------
    // TASK-1175: the async lane (the receiver's scope story). Every test
    // below constructs its own ops WITH asyncImportScope + a captured
    // outcome channel, the decode_probe2 async contract; the null-scope
    // suites above are the unchanged synchronous contract.
    // ------------------------------------------------------------------

    /** One construction site for the async-lane ops: scope + captured
     *  channel over a variable DAO (the busy, failure and Error tests
     *  swap the DAO; the default is the suite's own store). */
    private fun asyncOps(outcomes: MutableList<String>? = null, dao: LogDao = logDao): TestSpiOps =
        TestSpiOps(
            fake, ExternalModelStore(fake), FailLoudExternalImporter,
            appContext = context,
            transcriptTextStore = TranscriptTextStore(db, dao, db.transcriptPartDao()),
            asyncImportScope = CoroutineScope(Dispatchers.IO),
            asyncImportOutcome = { outcomes?.add(it) })

    /** The scripted consumer's own poll: op=backup_state until running
     *  flips false (the arms run on real IO dispatchers, so completion
     *  is awaited on real time, the awaitTerminal story). */
    private suspend fun awaitBackupStateDone(pollOps: TestSpiOps): org.json.JSONObject {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (System.nanoTime() < deadline) {
            val state = org.json.JSONObject(pollOps.handle(TestSpiOps.OP_BACKUP_STATE))
            if (!state.getBoolean("running")) return state
            Thread.sleep(20)
        }
        throw AssertionError("backup_state never left the running frame")
    }

    @Test
    fun `async export acks dispatched and lands the same reply on the state and the channel`() = runBlocking {
        seedRow("a1", 10L, "async text one")
        seedRow("a2", 20L, "async text two")
        fake._portableSettings.value = mapOf<String, Any>("auto_copy_enabled" to true)
        val outcomes = mutableListOf<String>()
        val exportOps = asyncOps(outcomes)

        val ack = org.json.JSONObject(exportOps.handle(TestSpiOps.OP_BACKUP_EXPORT, value = "async.zip"))

        assertEquals("backup_export", ack.getString("op"))
        assertTrue(ack.getBoolean("dispatched"))
        assertEquals("async.zip", ack.getString("file"))
        assertFalse("the ack carries no outcome fields", ack.has("outcome"))
        // While-running readability is pinned deterministically under the
        // latch in the busy test below; this one awaits the terminal frame.
        val state = awaitBackupStateDone(exportOps)
        assertEquals(false, state.getBoolean("running"))
        assertEquals(true, state.getBoolean("everRan"))
        assertEquals(TestSpiOps.OP_BACKUP_EXPORT, state.getString("kind"))
        assertEquals("async.zip", state.getString("file"))
        // The state carries the SAME content today's synchronous reply holds.
        assertEquals("backup_export_done", state.getString("outcome"))
        assertEquals(2, state.getInt("rows"))
        assertEquals(1, state.getInt("settingsKeys"))
        assertEquals(File(context.filesDir, "async.zip").length(), state.getLong("bytes"))
        // The outcome line is the reply itself: one line, the same fields.
        assertEquals(1, outcomes.size)
        val line = org.json.JSONObject(outcomes.first())
        assertEquals("backup_export", line.getString("op"))
        assertEquals(state.getString("path"), line.getString("path"))
        assertEquals(state.getLong("bytes"), line.getLong("bytes"))
        assertEquals(state.getInt("rows"), line.getInt("rows"))
        assertEquals(state.getInt("settingsKeys"), line.getInt("settingsKeys"))
        assertEquals(state.getString("outcome"), line.getString("outcome"))
        assertTrue("the archive exists", File(context.filesDir, "async.zip").isFile)
    }

    @Test
    fun `a second backup dispatch while one runs is refused and the first completes`() = runBlocking {
        seedRow("b1", 10L, "busy text")
        // Each refusal probe must PASS its own validation to reach the
        // busy check: the import arm needs an EXISTING file, and the
        // export arm needs a NON-existing one (an existing target is its
        // own synchronous refusal), so the two probes use different names.
        File(context.filesDir, "second-import.zip").writeBytes(byteArrayOf(1))
        val gate = CountDownLatch(1)
        val blocking = object : LogDao by logDao {
            override suspend fun pageExportLean(
                beforeTimestamp: Long,
                limit: Int,
            ): List<LogEntity> {
                // BOUNDED: a build that regresses to the synchronous lane
                // (the TASK-1175 red-proof shim) would run this export on
                // the caller and deadlock on an unbounded latch; the bound
                // makes that build FAIL the test after a stall instead.
                gate.await(20, TimeUnit.SECONDS)
                return logDao.pageExportLean(beforeTimestamp, limit)
            }
        }
        val blockedOps = asyncOps(dao = blocking)

        val first = org.json.JSONObject(blockedOps.handle(TestSpiOps.OP_BACKUP_EXPORT, value = "busy.zip"))
        assertTrue(first.getBoolean("dispatched"))
        // While the export holds the page walk the slot reads running...
        assertEquals(true, org.json.JSONObject(blockedOps.handle(TestSpiOps.OP_BACKUP_STATE)).getBoolean("running"))
        // ...and BOTH ops refuse a second dispatch: one slot, shared.
        for ((op, name) in listOf(
            TestSpiOps.OP_BACKUP_EXPORT to "second-export.zip",
            TestSpiOps.OP_BACKUP_IMPORT to "second-import.zip")) {
            val refused = org.json.JSONObject(blockedOps.handle(op, value = name))
            assertTrue("$op refusal names the state op",
                refused.getString("error").contains("backup_state"))
            assertTrue("$op refusal says already running",
                refused.getString("error").contains("already running"))
        }
        gate.countDown()
        val state = awaitBackupStateDone(blockedOps)
        // The refused dispatches did not disturb the running one.
        assertEquals("backup_export_done", state.getString("outcome"))
        assertTrue(File(context.filesDir, "busy.zip").isFile)
        assertEquals("the refused import target is untouched",
            1L, File(context.filesDir, "second-import.zip").length())
    }

    @Test
    fun `an async mid-export failure reports through state and leaves no archive`() = runBlocking {
        val throwing = object : LogDao by logDao {
            override suspend fun pageExportLean(
                beforeTimestamp: Long,
                limit: Int,
            ): List<LogEntity> = throw IllegalStateException("boom-async")
        }
        val outcomes = mutableListOf<String>()
        val failOps = asyncOps(outcomes, throwing)
        seedRow("f2", 10L, "text")

        val ack = org.json.JSONObject(failOps.handle(TestSpiOps.OP_BACKUP_EXPORT, value = "afail.zip"))
        assertTrue(ack.getBoolean("dispatched"))
        val state = awaitBackupStateDone(failOps)

        assertEquals("backup_export_failed", state.getString("outcome"))
        assertTrue(state.getString("error").contains("boom-async"))
        assertFalse("no final archive exists", File(context.filesDir, "afail.zip").exists())
        assertFalse("no partial .tmp is left behind",
            File(context.filesDir, "afail.zip.tmp").exists())
        assertEquals("the failed reply landed on the channel", 1, outcomes.size)
        assertEquals("backup_export_failed",
            org.json.JSONObject(outcomes.first()).getString("outcome"))
    }

    @Test
    fun `async import restores rows and reports the counters through state`() = runBlocking {
        seedRow("i1", 100L, "async import text")
        seedRow("i2", 200L, "async import text two")
        // The member ops (null scope) ride today's synchronous export: the
        // two contracts in one round trip.
        val export = exportReply()
        val name = File(export.getString("path")).name
        logDao.deleteByIdWithParts("i1")
        logDao.deleteByIdWithParts("i2")
        assertNull(logDao.getById("i1"))
        assertNull(logDao.getById("i2"))
        val outcomes = mutableListOf<String>()
        val importOps = asyncOps(outcomes)

        val ack = org.json.JSONObject(importOps.handle(TestSpiOps.OP_BACKUP_IMPORT, value = name))

        assertTrue(ack.getBoolean("dispatched"))
        assertEquals(name, ack.getString("file"))
        assertFalse(ack.has("outcome"))
        val state = awaitBackupStateDone(importOps)
        assertEquals(TestSpiOps.OP_BACKUP_IMPORT, state.getString("kind"))
        assertEquals(name, state.getString("file"))
        assertEquals("backup_import_done", state.getString("outcome"))
        assertEquals(2, state.getInt("imported"))
        assertEquals(0, state.getInt("dropped"))
        // The rows are back through the real merge.
        assertEquals("async import text", logDao.getById("i1")!!.result)
        assertEquals("async import text two", logDao.getById("i2")!!.result)
        assertEquals(1, outcomes.size)
        val line = org.json.JSONObject(outcomes.first())
        assertEquals("backup_import", line.getString("op"))
        assertEquals(state.getInt("imported"), line.getInt("imported"))
        assertEquals(state.getString("outcome"), line.getString("outcome"))
    }

    @Test
    fun `an escaped Error reports through state, frees the slot and emits no outcome line`() = runBlocking {
        // The bodies answer every Exception as their failed reply, so only
        // an Error exercises the dispatch helper's own Throwable arm: the
        // wedge-guard frame, no outcome line, and the finally that releases
        // the CAS so the NEXT dispatch is admitted.
        val erroring = object : LogDao by logDao {
            override suspend fun pageExportLean(
                beforeTimestamp: Long,
                limit: Int,
            ): List<LogEntity> = throw AssertionError("oom-async")
        }
        val outcomes = mutableListOf<String>()
        val errOps = asyncOps(outcomes, erroring)
        seedRow("e1", 10L, "text")

        val ack = org.json.JSONObject(errOps.handle(TestSpiOps.OP_BACKUP_EXPORT, value = "aerr.zip"))
        assertTrue(ack.getBoolean("dispatched"))
        val state = awaitBackupStateDone(errOps)

        assertEquals(false, state.getBoolean("running"))
        assertEquals(TestSpiOps.OP_BACKUP_EXPORT, state.getString("kind"))
        assertTrue(state.getString("error").contains("oom-async"))
        assertTrue("an escaped Error emits no outcome line", outcomes.isEmpty())
        // The finally released the slot: a fresh dispatch on a HEALTHY
        // lane is admitted and completes (a wedged CAS would refuse it
        // here; the slot is companion state, so cross-instance admission
        // still proves the release).
        seedRow("e2", 20L, "more text")
        val healthyOps = asyncOps()
        val second = org.json.JSONObject(
            healthyOps.handle(TestSpiOps.OP_BACKUP_EXPORT, value = "aerr2.zip"))
        assertTrue(second.getBoolean("dispatched"))
        assertEquals("backup_export_done", awaitBackupStateDone(healthyOps).getString("outcome"))
    }
}
