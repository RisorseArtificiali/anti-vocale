package com.antivocale.app.ui.viewmodel

import android.content.ContentResolver
import android.net.Uri
import com.antivocale.app.R
import com.antivocale.app.data.BackupArchiveCodec
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.testing.BackupArchiveFixtures
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * TASK-847 (code-review F8 of the backup delta): the SettingsViewModel
 * backup arms. Construction goes through [SettingsViewModelTestHelper]
 * (TASK-848); the arms' seams are the resolver-stubbed Application and the
 * hoisted DAO. The arms run on Dispatchers.IO by design (SAF I/O), so each
 * test polls the terminal state on real time instead of advancing the test
 * scheduler.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelBackupTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var harness: SettingsViewModelTestHelper
    private lateinit var fakePrefs: FakePreferencesManager
    private lateinit var logDao: LogDao
    private lateinit var viewModel: SettingsViewModel

    private val resolver = mockk<ContentResolver>(relaxed = true)

    /** android.net.Uri is a null stub off Robolectric; a relaxed mock is
     *  the only instantiable Uri, and it survives the $uri interpolation
     *  in the arms' log lines (the resolver stubs match any Uri). */
    private val testUri: Uri = mockk(relaxed = true)

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        // The shared construction harness (TASK-848); the backup arms'
        // seams: a resolver-stubbed Application and the hoisted DAO.
        harness = register(SettingsViewModelTestHelper(
            application = mockk(relaxed = true) {
                every { contentResolver } returns resolver
            },
        ))
        fakePrefs = harness.fakePrefs
        logDao = harness.logDao
        viewModel = harness.viewModel
    }

    /**
     * One valid archive: the portable setting plus two history rows
     * (TASK-1174: built on the shared BackupArchiveFixtures, the one
     * crafted-archive builder for every backup suite).
     */
    private fun validArchive(): ByteArray {
        val r1 = BackupArchiveFixtures.row("r1", 100L)
        val r2 = BackupArchiveFixtures.row("r2", 200L)
        return BackupArchiveFixtures.archive(
            settings = mapOf("auto_copy_enabled" to true),
            historyLines = listOf(BackupArchiveFixtures.lineOf(r1), BackupArchiveFixtures.lineOf(r2)))
    }

    /** A stream factory: every openInputStream(uri) gets a FRESH stream. */
    private fun stubArchiveBytes(bytes: ByteArray) {
        every { resolver.openInputStream(any<Uri>()) } answers {
            ByteArrayInputStream(bytes)
        }
    }

    @Test
    fun `an unreadable archive applies nothing and fails honestly`() = runBlocking {
        stubArchiveBytes("this is not a zip".toByteArray())

        viewModel.importBackup(testUri)
        val state = viewModel.awaitBackupTerminalState()

        assertEquals(
            SettingsViewModel.BackupState.Failed(false, R.string.backup_import_failed),
            state)
        assertTrue("nothing applied for an unreadable archive",
            fakePrefs._portableSettings.value.isEmpty())
    }

    @Test
    fun `a history write failure keeps the settings and reports its own outcome`() = runBlocking {
        stubArchiveBytes(validArchive())
        io.mockk.coEvery { harness.transcriptTextStore.importRows(any()) } throws RuntimeException("disk full")

        viewModel.importBackup(testUri)
        val state = viewModel.awaitBackupTerminalState()

        assertEquals(
            SettingsViewModel.BackupState.Failed(false, R.string.backup_import_history_failed),
            state)
        assertEquals(
            "the settings ARE applied when only the history write fails",
            mapOf<String, Any>("auto_copy_enabled" to true),
            fakePrefs._portableSettings.value)
    }

    @Test
    fun `the happy path imports settings and merges rows with counts`() = runBlocking {
        // One good page of two rows, then a malformed line: dropped = 1.
        val r1 = BackupArchiveFixtures.row("r1", 100L)
        val r2 = BackupArchiveFixtures.row("r2", 200L)
        stubArchiveBytes(BackupArchiveFixtures.archive(
            settings = mapOf("auto_copy_enabled" to true),
            historyLines = listOf(
                BackupArchiveFixtures.lineOf(r1),
                BackupArchiveFixtures.lineOf(r2),
                "{ not json")))
        val chunks = slot<List<LogEntity>>()
        io.mockk.coEvery { harness.transcriptTextStore.importRows(capture(chunks)) } returns Unit

        viewModel.importBackup(testUri)
        val state = viewModel.awaitBackupTerminalState()

        assertEquals(
            SettingsViewModel.BackupState.Done(
                export = false,
                messageRes = R.string.backup_import_done,
                args = listOf(2, 1)),
            state)
        assertEquals(listOf("r1", "r2"), chunks.captured.map { it.id })
        io.mockk.coVerify(exactly = 1) { harness.transcriptTextStore.importRows(any()) }
        assertEquals(mapOf<String, Any>("auto_copy_enabled" to true),
            fakePrefs._portableSettings.value)
    }

    @Test
    fun `a duplicate-taskId archive line drops and counts across chunks`() = runBlocking {
        // TASK-1131: two lines sharing one taskId (a corrupt merge or a
        // foreign archive) tear each other at the store, so the chunk
        // stream drops every line whose taskId a previous line of THIS
        // import run already claimed; the duplicate counts as dropped.
        val first = BackupArchiveFixtures.row("dup-a", 100L)
        val twin = BackupArchiveFixtures.row("dup-b", 200L).copy(taskId = first.taskId)
        stubArchiveBytes(BackupArchiveFixtures.archive(
            settings = mapOf("auto_copy_enabled" to true),
            historyLines = listOf(
                BackupArchiveFixtures.lineOf(first),
                BackupArchiveFixtures.lineOf(twin))))
        val chunks = mutableListOf<List<LogEntity>>()
        io.mockk.coEvery { harness.transcriptTextStore.importRows(any()) } answers {
            chunks.addFirst(arg(0)); Unit
        }

        viewModel.importBackup(testUri)
        val state = viewModel.awaitBackupTerminalState()

        assertEquals(
            SettingsViewModel.BackupState.Done(
                export = false,
                messageRes = R.string.backup_import_done,
                args = listOf(1, 1)),
            state)
        assertEquals("only the first line reaches the store",
            listOf("dup-a"), chunks.single().map { it.id })
    }

    @Test
    fun `export writes a readable archive and reports under its own card`() = runBlocking {
        val written = ByteArrayOutputStream()
        every { resolver.openOutputStream(any<Uri>()) } answers { written }
        // ONE page of two rows: a short page ends the keyset walk (the
        // codec breaks before re-querying), so there is no second call to
        // answer. TASK-1122: the export arms ride the parts seam (lean
        // paged rows + fullTextOf), not the retired full-row pageBefore.
        io.mockk.coEvery { harness.transcriptTextStore.pageExportRows(any(), any()) } returns
            listOf(BackupArchiveFixtures.row("e1", 10L), BackupArchiveFixtures.row("e2", 20L))
        io.mockk.coEvery { harness.transcriptTextStore.fullTextOf(any()) } returns "exported text"
        fakePrefs._portableSettings.value = mapOf<String, Any>("auto_copy_enabled" to true)

        viewModel.exportBackup(testUri)
        val state = viewModel.awaitBackupTerminalState()

        assertEquals(
            SettingsViewModel.BackupState.Done(true, R.string.backup_export_done),
            state)
        val bytes = written.toByteArray()
        // The USER's current settings ride the archive (a regression that
        // exports an empty settings map fails here, not in the field).
        assertEquals(mapOf<String, Any>("auto_copy_enabled" to true),
            BackupArchiveCodec.parse(bytes))
        assertEquals(listOf("e1", "e2") to 0, BackupArchiveFixtures.readHistoryIds(bytes))
    }

    // ---- TASK-1174 AC#3: cancellation propagates on the ViewModel path
    // (the parity the TEST_SPI ops already keep). Observed RED before the
    // shared-core change: today the plain-Exception catches fold a
    // cancellation into BackupState.Failed, killing the scope's contract
    // (the page closing cancels viewModelScope mid-export; reporting that
    // as a user-facing failure is wrong).

    @Test
    fun `a cancellation during the export propagates instead of reporting Failed`() = runBlocking {
        // The relaxed resolver already answers openOutputStream with a
        // mock stream; only the page seam needs to fail.
        io.mockk.coEvery { harness.transcriptTextStore.pageExportRows(any(), any()) } throws
            CancellationException("scope cancelled mid-export")

        val job = viewModel.exportBackup(testUri)
        job.join()

        assertTrue("the cancellation propagated out of the export arm", job.isCancelled)
        assertTrue("a cancelled scope reports no Failed outcome",
            viewModel.backupState.value !is SettingsViewModel.BackupState.Failed)
    }

    @Test
    fun `a cancellation during the history merge propagates instead of reporting Failed`() = runBlocking {
        stubArchiveBytes(validArchive())
        io.mockk.coEvery { harness.transcriptTextStore.importRows(any()) } throws
            CancellationException("scope cancelled mid-merge")

        val job = viewModel.importBackup(testUri)
        job.join()

        assertTrue("the cancellation propagated out of the history arm", job.isCancelled)
        assertTrue("a cancelled scope reports no Failed outcome",
            viewModel.backupState.value !is SettingsViewModel.BackupState.Failed)
    }

    @Test
    fun `a cancellation during the settings pass propagates instead of reporting Failed`() = runBlocking {
        // The settings pass's own read (the codec's readSettings over the
        // resolver's stream) is where the cancellation surfaces; the
        // same outer catch site an unopenable pick would reach.
        io.mockk.mockkObject(BackupArchiveCodec)
        every { BackupArchiveCodec.readSettings(any()) } throws
            CancellationException("scope cancelled mid-settings")

        val job = viewModel.importBackup(testUri)
        job.join()

        assertTrue("the cancellation propagated out of the settings arm", job.isCancelled)
        assertTrue("a cancelled scope reports no Failed outcome",
            viewModel.backupState.value !is SettingsViewModel.BackupState.Failed)
    }
}
