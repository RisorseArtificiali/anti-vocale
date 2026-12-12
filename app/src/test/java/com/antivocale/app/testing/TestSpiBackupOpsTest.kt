package com.antivocale.app.testing

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.antivocale.app.data.BackupArchiveCodec
import com.antivocale.app.data.BackupHistoryCodec
import com.antivocale.app.data.ExternalModelImportOperations
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.data.local.AppDatabase
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.data.local.TranscriptTextStore
import java.io.File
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

    /** The importer is never touched by the backup ops; the conformance
     *  suite's minimal stub shape. */
    private val stubImporter = object : ExternalModelImportOperations {
        override suspend fun importFromDirectory(src: File, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, displayName: String?, linkedCatalog: com.antivocale.app.data.LinkedCatalogRef?, licence: String?): ExternalModelRecord = throw UnsupportedOperationException()
        override suspend fun importFromTreeUri(context: android.content.Context, treeUri: android.net.Uri, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean): ExternalModelRecord = throw UnsupportedOperationException()
        override suspend fun importFromUrl(url: String, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, onProgress: com.antivocale.app.data.ExternalImportProgress): ExternalModelRecord = throw UnsupportedOperationException()
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        logDao = db.logDao()
        store = TranscriptTextStore(db, logDao, db.transcriptPartDao())
        fake = FakePreferencesManager()
        ops = TestSpiOps(
            fake, ExternalModelStore(fake), stubImporter,
            appContext = context, transcriptTextStore = store)
    }

    @After
    fun tearDown() {
        try { db.close() } catch (_: Exception) {}
    }

    /** One SUCCESS row with a distinct timestamp (the keyset pager needs
     *  distinct stamps to walk; a short page ends the walk). */
    private fun seedRow(id: String, timestamp: Long, text: String) = runBlocking {
        logDao.insert(LogEntity(
            id = id, timestamp = timestamp, taskId = "task-$id",
            type = "AUDIO", status = "SUCCESS", result = text))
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
        file.inputStream().use { stream ->
            val reader = BackupArchiveCodec.openHistoryReader(stream)
            val collected = mutableListOf<String>()
            BackupHistoryCodec.readHistoryEntryChunked(reader!!) { chunk ->
                collected.addAll(chunk.map { it.id })
            }
            assertTrue(collected.isEmpty())
        }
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
        // A crafted archive (the SettingsViewModelBackupTest fixture shape):
        // two good rows, one sharing r1's taskId (duplicate-dropped), one
        // malformed line (malformed-dropped).
        val r1 = LogEntity(
            id = "c1", timestamp = 100L, taskId = "task-c1",
            type = "AUDIO", status = "SUCCESS", result = "text c1")
        val twin = r1.copy(id = "c2", timestamp = 150L)
        val bytes = java.io.ByteArrayOutputStream().let { out ->
            java.util.zip.ZipOutputStream(out).use { zip ->
                BackupArchiveCodec.writeSettingsEntries(
                    zip, mapOf<String, Any>("auto_copy_enabled" to true), "test", 1L)
                zip.putNextEntry(java.util.zip.ZipEntry(BackupHistoryCodec.HISTORY_ENTRY))
                zip.write(listOf(
                    BackupHistoryCodec.rowToJson(r1, r1.result, r1.segments).toString(),
                    BackupHistoryCodec.rowToJson(twin, twin.result, twin.segments).toString(),
                    "{ not json").joinToString("\n").toByteArray())
                zip.closeEntry()
            }
            out.toByteArray()
        }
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
            fake, ExternalModelStore(fake), stubImporter,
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
}
