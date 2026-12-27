package com.antivocale.app.testing

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.antivocale.app.R
import com.antivocale.app.data.BackupArchiveCodec
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.local.AppDatabase
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.data.local.TranscriptTextStore
import com.antivocale.app.ui.viewmodel.SettingsViewModel
import com.antivocale.app.ui.viewmodel.SettingsViewModelTestHelper
import com.antivocale.app.ui.viewmodel.ViewModelTeardownTest
import com.antivocale.app.ui.viewmodel.awaitBackupTerminalState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TASK-1174 AC#2: the characterization pin, written BEFORE the shared-core
 * extraction and green on the pre-refactor tree. Both callers of the
 * settings backup archive (SettingsViewModel through the SAF resolver
 * seam, the TEST_SPI ops through the files-dir lane) consume the SAME
 * crafted archives and must answer the same outcomes and counters; the
 * extraction changes where the logic lives, never what either lane
 * answers. Every archive here is built from invented phrases.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class BackupLanesCharacterizationTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()
    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val testUri: Uri = mockk(relaxed = true)

    private lateinit var harness: SettingsViewModelTestHelper
    private lateinit var viewModel: SettingsViewModel
    private lateinit var vmPrefs: FakePreferencesManager

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var logDao: LogDao
    private lateinit var store: TranscriptTextStore
    private lateinit var spiPrefs: FakePreferencesManager
    private lateinit var ops: TestSpiOps

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        harness = register(SettingsViewModelTestHelper(
            application = mockk(relaxed = true) {
                every { contentResolver } returns resolver
            },
        ))
        viewModel = harness.viewModel
        vmPrefs = harness.fakePrefs

        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        logDao = db.logDao()
        store = TranscriptTextStore(db, logDao, db.transcriptPartDao())
        spiPrefs = FakePreferencesManager()
        ops = TestSpiOps(
            spiPrefs, ExternalModelStore(spiPrefs), FailLoudExternalImporter,
            appContext = context, transcriptTextStore = store)
    }

    /** Runs before the base class's ordered teardown (db is not a mock,
     *  so the order carries no dispatcher risk). */
    @After
    fun closeDb() {
        try { db.close() } catch (_: Exception) {}
    }

    /** The shared poll (TASK-1174): the arms run on real IO dispatchers,
     *  so the terminal state is awaited on real time. */
    private suspend fun awaitTerminal(): SettingsViewModel.BackupState =
        viewModel.awaitBackupTerminalState()

    /** One crafted import archive both lanes consume: two good rows, a
     *  third sharing k1's taskId (duplicate-dropped), one malformed line
     *  (malformed-dropped). Expected counters: imported=2, dropped=2. */
    private fun craftedImportArchive(): ByteArray {
        val r1 = BackupArchiveFixtures.row("k1", 100L)
        val r2 = BackupArchiveFixtures.row("k2", 200L)
        val twin = r1.copy(id = "k3", timestamp = 150L)
        return BackupArchiveFixtures.archive(
            settings = mapOf("auto_copy_enabled" to true),
            historyLines = listOf(
                BackupArchiveFixtures.lineOf(r1),
                BackupArchiveFixtures.lineOf(r2),
                BackupArchiveFixtures.lineOf(twin),
                "{ not json"))
    }

    private suspend fun historyIdsOf(bytes: ByteArray): List<String> =
        BackupArchiveFixtures.readHistoryIds(bytes).first

    private fun seedRow(id: String, timestamp: Long, text: String) = runBlocking {
        logDao.insert(BackupArchiveFixtures.row(id, timestamp).copy(result = text))
    }

    @Test
    fun `both lanes import the same crafted archive with the same counters`() = runBlocking {
        val bytes = craftedImportArchive()

        every { resolver.openInputStream(any<Uri>()) } answers {
            ByteArrayInputStream(bytes)
        }
        viewModel.importBackup(testUri)
        val vmDone = awaitTerminal() as SettingsViewModel.BackupState.Done

        File(context.filesDir, "char-import.zip").writeBytes(bytes)
        val spi = org.json.JSONObject(
            ops.handle(TestSpiOps.OP_BACKUP_IMPORT, value = "char-import.zip"))

        assertEquals(R.string.backup_import_done, vmDone.messageRes)
        assertEquals("imported matches the SPI lane", spi.getInt("imported"), vmDone.args[0])
        assertEquals("dropped matches the SPI lane", spi.getInt("dropped"), vmDone.args[1])
        assertEquals(2, spi.getInt("imported"))
        assertEquals(1, spi.getInt("duplicatesDropped"))
        assertEquals(1, spi.getInt("malformedDropped"))
        assertEquals(2, spi.getInt("dropped"))
        // Both lanes applied the same settings.
        assertEquals(mapOf<String, Any>("auto_copy_enabled" to true),
            vmPrefs._portableSettings.value)
        assertEquals(mapOf<String, Any>("auto_copy_enabled" to true),
            spiPrefs._portableSettings.value)
        // The real store landed exactly the two surviving rows.
        assertEquals("k1", logDao.getById("k1")!!.id)
        assertEquals("k2", logDao.getById("k2")!!.id)
        assertNull("the duplicate line never lands", logDao.getById("k3"))
    }

    @Test
    fun `both lanes export the same crafted history with the same counts`() = runBlocking {
        // VM lane: one page of two rows through the parts seam, in the
        // keyset walk's real order (timestamp-descending, as the Room lane
        // below produces it).
        val written = ByteArrayOutputStream()
        every { resolver.openOutputStream(any<Uri>()) } answers { written }
        coEvery { harness.transcriptTextStore.pageExportRows(any(), any()) } returns
            listOf(BackupArchiveFixtures.row("x2", 20L), BackupArchiveFixtures.row("x1", 10L))
        coEvery { harness.transcriptTextStore.fullTextOf(any()) } returns "exported text"
        vmPrefs._portableSettings.value = mapOf<String, Any>("auto_copy_enabled" to true)
        viewModel.exportBackup(testUri)
        assertEquals(
            SettingsViewModel.BackupState.Done(true, R.string.backup_export_done),
            awaitTerminal())

        // SPI lane: the same two rows in the real store.
        seedRow("x1", 10L, "first text")
        seedRow("x2", 20L, "second text")
        spiPrefs._portableSettings.value = mapOf<String, Any>("auto_copy_enabled" to true)
        val spi = org.json.JSONObject(
            ops.handle(TestSpiOps.OP_BACKUP_EXPORT, value = "char-export.zip"))

        assertEquals(1, spi.getInt("settingsKeys"))
        assertEquals(2, spi.getInt("rows"))
        val spiBytes = File(context.filesDir, "char-export.zip").readBytes()
        assertEquals("both lanes wrote the same settings map",
            BackupArchiveCodec.parse(written.toByteArray()),
            BackupArchiveCodec.readSettings(spiBytes.inputStream()))
        assertEquals("both lanes wrote the same history ids",
            listOf("x2", "x1"), historyIdsOf(written.toByteArray()))
        assertEquals(listOf("x2", "x1"), historyIdsOf(spiBytes))
    }

    @Test
    fun `both lanes answer the same import-failed outcome for an unreadable archive`() = runBlocking {
        val bytes = "this is not a zip".toByteArray()

        every { resolver.openInputStream(any<Uri>()) } answers {
            ByteArrayInputStream(bytes)
        }
        viewModel.importBackup(testUri)
        val vmState = awaitTerminal()

        File(context.filesDir, "char-bad.zip").writeBytes(bytes)
        val spi = org.json.JSONObject(
            ops.handle(TestSpiOps.OP_BACKUP_IMPORT, value = "char-bad.zip"))

        assertEquals(
            SettingsViewModel.BackupState.Failed(false, R.string.backup_import_failed),
            vmState)
        assertEquals("backup_import_failed", spi.getString("outcome"))
        assertTrue("the VM lane applied nothing", vmPrefs._portableSettings.value.isEmpty())
        assertTrue("the SPI lane applied nothing", spiPrefs._portableSettings.value.isEmpty())
    }

    @Test
    fun `both lanes keep the settings and answer the history-failed outcome`() = runBlocking {
        val r1 = BackupArchiveFixtures.row("h1", 100L)
        val bytes = BackupArchiveFixtures.archive(
            settings = mapOf("auto_copy_enabled" to true),
            historyLines = listOf(BackupArchiveFixtures.lineOf(r1)))

        every { resolver.openInputStream(any<Uri>()) } answers {
            ByteArrayInputStream(bytes)
        }
        coEvery { harness.transcriptTextStore.importRows(any()) } throws RuntimeException("disk full")
        viewModel.importBackup(testUri)
        val vmState = awaitTerminal()

        // SPI lane: the real store's DAO throws mid-merge (the delegating
        // seam TestSpiBackupOpsTest established for driving store faults).
        val throwing = object : LogDao by logDao {
            override suspend fun insert(log: LogEntity) = throw IllegalStateException("disk full spi")
        }
        val failOps = TestSpiOps(
            spiPrefs, ExternalModelStore(spiPrefs), FailLoudExternalImporter,
            appContext = context,
            transcriptTextStore = TranscriptTextStore(db, throwing, db.transcriptPartDao()))
        File(context.filesDir, "char-hfail.zip").writeBytes(bytes)
        val spi = org.json.JSONObject(
            failOps.handle(TestSpiOps.OP_BACKUP_IMPORT, value = "char-hfail.zip"))

        assertEquals(
            SettingsViewModel.BackupState.Failed(false, R.string.backup_import_history_failed),
            vmState)
        assertEquals("backup_import_history_failed", spi.getString("outcome"))
        assertEquals("the VM lane kept the settings",
            mapOf<String, Any>("auto_copy_enabled" to true), vmPrefs._portableSettings.value)
        assertEquals("the SPI lane kept the settings",
            mapOf<String, Any>("auto_copy_enabled" to true), spiPrefs._portableSettings.value)
    }
}
