package com.antivocale.app.ui.viewmodel

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.data.StagedAudioOrphanSweeper
import com.antivocale.app.data.local.AppDatabase
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.staticRegistry
import com.antivocale.app.testing.await
import com.antivocale.app.util.SharedAudioHandler
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1335 (premortem-revised): what the History deletion arms do at
 * deletion time. The arms remove rows, sessions and bubble shortcuts, arm
 * the deferred orphan sweep, and touch NO file: the premortem's Undo,
 * in-flight and hand-staged stories all die on an unlink-at-delete, so the
 * file's fate belongs to [StagedAudioOrphanSweeper] after the grace (its
 * own suite pins the pass's laws). The sweeper here is a mock: these tests
 * pin the ARMS' contract, not the pass's. The row-deletion and arm hops
 * are awaited through the shared [await] (real-time poll over the Room
 * executor, the repo's one wait family; the grace itself is never waited
 * here, it is the sweeper suite's virtual-clock fact).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LogsViewModelDeleteArmTest : ViewModelTeardownTest() {

    private lateinit var db: AppDatabase
    private lateinit var logDao: LogDao
    private lateinit var viewModel: LogsViewModel
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var stagedDir: File
    private lateinit var orphanSweeper: StagedAudioOrphanSweeper

    // A field (not the constructor default) so the harness cancels it.
    private val appScope = register(CoroutineScope(SupervisorJob() + Dispatchers.IO))

    private var sweepArmed = false

    @Before
    fun setUp() {
        // Real unconfined Main: the deletion arms launch into viewModelScope
        // and their Room writes are observable without a dispatcher swap.
        Dispatchers.setMain(Dispatchers.Unconfined)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        logDao = db.logDao()
        stagedDir = SharedAudioHandler.stagedCopyDir(context).apply { mkdirs() }
        orphanSweeper = mockk(relaxed = true)
        sweepArmed = false
        // The arm probe: the arms' coroutine lands the schedule call after
        // its Room and shortcut hops, so the verify awaits this flag.
        every { orphanSweeper.scheduleAfterRowDeletion() } answers { sweepArmed = true }
        viewModel = register(LogsViewModel(
            mockk<TranscriptionBackendManager>(relaxed = true) {
                every { activeBackendId } returns MutableStateFlow("sherpa-onnx")
            },
            logDao,
            stubPreferencesManager(),
            staticRegistry(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            context,
            orchestrator = mockk(relaxed = true),
            duplicateGuard = mockk(relaxed = true),
            appScope = appScope,
            transcriptTextStore = viewModelPartsStore(),
            orphanSweeper = orphanSweeper,
        ))
    }

    /** Mock-free leftover reclaim, after the ordered teardown. */
    override fun afterTeardown() {
        try { db.close() } catch (_: Exception) {}
        stagedDir.deleteRecursively()
    }

    private fun stage(name: String): File {
        // The fixtures follow the app's own staging-name contract so they
        // read as copies the app could really have staged.
        assertTrue("fixture '$name' is not an app staging name",
            SharedAudioHandler.isAppStagedName(name))
        return File(stagedDir, name).apply { writeText("invented clip bytes $name") }
    }

    private suspend fun seedRow(id: String, filePath: String?) {
        logDao.insert(LogEntity(
            id = id, timestamp = System.currentTimeMillis(), taskId = "task-$id",
            type = "AUDIO", status = "SUCCESS", result = "trascrizione di $id",
            filePath = filePath, modelName = "Parakeet"))
    }

    @Test
    fun `single delete removes the row, arms the sweep, keeps the file`() = runTest {
        val clip = stage("shared_1765773000000_deadbeef.opus")
        seedRow("one", clip.absolutePath)

        viewModel.deleteLog("one")
        await("the row deletion landed") { logDao.getById("one") == null }
        await("the sweep arm landed") { sweepArmed }

        verify(exactly = 1) { orphanSweeper.scheduleAfterRowDeletion() }
        assertTrue("no unlink at deletion time: the file waits for the deferred pass",
            clip.exists())
    }

    @Test
    fun `clear all wipes the rows, arms the sweep, keeps the files`() = runTest {
        val first = stage("shared_1765773000000_aaaaaaaa.opus")
        val second = stage("shared_1765773000001_bbbbbbbb.opus")
        seedRow("c1", first.absolutePath)
        seedRow("c2", second.absolutePath)

        viewModel.clearLogs()
        await("the wipe landed") {
            logDao.getById("c1") == null && logDao.getById("c2") == null
        }
        await("the sweep arm landed") { sweepArmed }

        verify(exactly = 1) { orphanSweeper.scheduleAfterRowDeletion() }
        assertTrue(first.exists())
        assertTrue(second.exists())
    }

    @Test
    fun `the 24h sweep remains the reclaimer of last resort`() = runTest {
        val clip = stage("shared_1765773000009_c0ffee00.opus")
        assertTrue("the backdate landed (an aged copy, not a fresh one)",
            clip.setLastModified(System.currentTimeMillis() - 25 * 60 * 60 * 1000L))

        SharedAudioHandler.cleanupOldFiles(context)

        assertFalse("an aged app-staged copy with no row behind it goes to the sweep",
            clip.exists())
    }
}
