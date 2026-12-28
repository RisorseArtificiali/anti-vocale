package com.antivocale.app.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.data.local.AppDatabase
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.data.local.SessionDao
import com.antivocale.app.data.local.TranscriptionSessionEntity
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1335 (premortem-revised): the deferred orphan sweep's law. The pass's
 * DECISIONS are pinned by direct [StagedAudioOrphanSweeper.sweepOrphans]
 * calls against a real in-memory Room (the call runs inside the test body,
 * so every ownership check is evaluated before the next statement, with no
 * waits at all). The pass's TIME is pinned separately on the test
 * scheduler with fake DAOs: the grace, the re-arm and the startup arm are
 * virtual-clock facts, and the coordinator's rule is that no test depends
 * on a real wait (the fake DAOs remove the only real hop, so the whole
 * pass is deterministic inside runCurrent). The service half of exemption
 * (c) rides the internal constructor's provider seam (a Robolectric suite
 * cannot drive the live service; the stories name the paths a queued or
 * mid-drain request would hold). Staging names follow the app's real
 * contract, shared_<millis>_<8hex> and the voicenote_ prefix, so every
 * keep passes for its own reason, never because a fixture fell outside
 * the app's name patterns.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StagedAudioOrphanSweeperTest {

    private lateinit var db: AppDatabase
    private lateinit var logDao: LogDao
    private lateinit var sessionDao: SessionDao
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var stagedDir: File

    /** The service half of exemption (c), the paths a queued or mid-drain
     *  request would hold; also the pass's run probe (called once per pass
     *  that reaches the holders stage). */
    private var serviceHeldPaths: Set<String> = emptySet()
    private var passRuns: Int = 0

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        logDao = db.logDao()
        sessionDao = db.sessionDao()
        stagedDir = com.antivocale.app.util.SharedAudioHandler.stagedCopyDir(context)
            .apply { mkdirs() }
        serviceHeldPaths = emptySet()
        passRuns = 0
    }

    @After
    fun tearDown() {
        try { db.close() } catch (_: Exception) {}
        stagedDir.deleteRecursively()
    }

    /** The law sweeper: real Room, the provider seam, direct calls. */
    private fun lawSweeper() = StagedAudioOrphanSweeper(
        context, logDao, sessionDao,
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        .apply { inFlightRequestPaths = { serviceHeldPaths } }

    /** The time sweeper: fake DAOs (no real hop, the pass completes inside
     *  runCurrent), the run probe on the provider seam, and the launch
     *  context left empty so the pass inherits the test scope's scheduler
     *  and the grace stays virtual time. */
    private fun timeSweeper(scope: kotlinx.coroutines.CoroutineScope) = StagedAudioOrphanSweeper(
        context, io.mockk.mockk<LogDao>(relaxed = true),
        io.mockk.mockk<SessionDao>(relaxed = true), scope)
        .apply {
            sweepLaunchContext = kotlin.coroutines.EmptyCoroutineContext
            inFlightRequestPaths = { passRuns++; serviceHeldPaths }
        }

    private fun stage(name: String): File {
        // The app-staged fixtures must match the app's own name contract,
        // or the pass would skip them for a reason no story names.
        assertTrue("fixture '$name' is not an app staging name",
            com.antivocale.app.util.SharedAudioHandler.isAppStagedName(name))
        return File(stagedDir, name).apply { writeText("invented clip bytes $name") }
    }

    private suspend fun seedRow(id: String, filePath: String?) {
        logDao.insert(LogEntity(
            id = id, timestamp = System.currentTimeMillis(), taskId = "task-$id",
            type = "AUDIO", status = "SUCCESS", result = "trascrizione di $id",
            filePath = filePath, modelName = "Parakeet"))
    }

    /** A parked session row holding [path] (the 24h sweep's own exemption
     *  source; the pass shares it for exemption (c)'s session half). */
    private suspend fun seedSession(taskId: String, path: String) {
        sessionDao.upsertSession(TranscriptionSessionEntity(
            taskId = taskId, filePath = path, fileSizeBytes = 1024L, fileMtimeMs = 42L,
            backendId = "parakeet", modelPath = "/models/parakeet-tdt", source = "SHARE",
            state = TranscriptionSessionEntity.STATE_PAUSED_USER,
            createdAtMs = 1L, updatedAtMs = 1L))
    }

    // ---- The pass's decisions, against the real Room (no waits: the
    // direct call returns only after every check has run).

    /** STORY 1 (premortem finding 1, Undo): a delete followed by a re-add.
     *  The pass that runs after the grace sees the re-added row, so
     *  exemption (b) keeps the file. */
    @Test
    fun `a delete undone keeps the file`() = runTest {
        val clip = stage("shared_1765773000000_deadbeef.opus")
        seedRow("gone", clip.absolutePath)
        val orphanSweeper = lawSweeper()

        logDao.deleteByIdWithParts("gone")
        // The Undo snackbar's re-add (addLog) lands inside the grace.
        seedRow("undone", clip.absolutePath)
        orphanSweeper.sweepOrphans()

        assertTrue("a re-added row owns the file again, so the pass keeps it",
            clip.exists())
    }

    /** STORY 2 (premortem finding 2, in-flight work): a QUEUED or PROCESSING
     *  row deleted under a live request. The row is gone (the row-count
     *  guard of the rejected plan read zero precisely here); the request
     *  itself holds the path, so exemption (c) keeps the file. */
    @Test
    fun `a deleted queued row's file stays while the request is alive`() = runTest {
        val clip = stage("shared_1765773000001_cafebabe.opus")
        seedRow("inflight", clip.absolutePath)
        val orphanSweeper = lawSweeper()
        serviceHeldPaths = setOf(clip.absolutePath)

        logDao.deleteByIdWithParts("inflight")
        orphanSweeper.sweepOrphans()

        assertTrue("the queued request still consumes the file", clip.exists())
    }

    /** STORY 3 (premortem finding 2, the clear-all arm): a wipe during a
     *  batch. The queued item's file stays held by the request; the
     *  genuinely orphaned copy beside it goes. */
    @Test
    fun `a wipe during a queue keeps the queue's file and takes the orphan`() = runTest {
        val held = stage("shared_1765773000002_aaaaaaaa.opus")
        val orphan = stage("shared_1765773000003_bbbbbbbb.opus")
        seedRow("q1", held.absolutePath)
        seedRow("r1", orphan.absolutePath)
        val orphanSweeper = lawSweeper()
        serviceHeldPaths = setOf(held.absolutePath)

        logDao.deleteAllWithParts()
        orphanSweeper.sweepOrphans()

        assertTrue("the queued request's file survives the wipe's pass", held.exists())
        assertFalse("the wipe's orphaned copy goes", orphan.exists())
    }

    /** STORY 4 (premortem finding 4, two spellings): one file, two stored
     *  spellings of its path. Deleting one row must not take the file the
     *  other row still names, so ownership compares CANONICAL paths on
     *  both sides, never raw strings. */
    @Test
    fun `a second row's alternate spelling keeps the file`() = runTest {
        val clip = stage("shared_1765773000004_beefc0de.opus")
        // The Tasker guide's /data/data shape modeled with an in-tree
        // detour: a different raw string that canonicalizes onto the file.
        val alternateSpelling = clip.absolutePath
            .replace("shared_audio/", "shared_audio/../shared_audio/")
        assertTrue("the alternate spelling must differ as a raw string",
            alternateSpelling != clip.absolutePath)
        assertEquals("the alternate spelling must canonicalize onto the file",
            File(clip.absolutePath).canonicalFile, File(alternateSpelling).canonicalFile)
        seedRow("deleted", clip.absolutePath)
        seedRow("owner", alternateSpelling)
        val orphanSweeper = lawSweeper()

        logDao.deleteByIdWithParts("deleted")
        orphanSweeper.sweepOrphans()

        assertTrue("the surviving row's alternate spelling still owns the file",
            clip.exists())
    }

    /** STORY 5 (premortem finding 7, hand-staged fixtures): a clip an
     *  operator copied into shared_audio by hand is never ours to take,
     *  orphan or not. */
    @Test
    fun `a hand-copied fixture stays`() = runTest {
        val handClip = File(stagedDir, "test_voice.wav").apply {
            writeText("invented operator fixture") }
        val orphanSweeper = lawSweeper()

        orphanSweeper.sweepOrphans()

        assertTrue("only the app's own staging names are ever reclaimed",
            handClip.exists())
    }

    /** The pass's positive law, both app staging name shapes: after the
     *  grace a genuinely orphaned staged copy disappears. */
    @Test
    fun `an orphan disappears, both staging name shapes`() = runTest {
        val shared = stage("shared_1765773000005_feedface.opus")
        val voiceNote = stage("voicenote_PTT-20261228-WA0001.opus")
        val orphanSweeper = lawSweeper()

        orphanSweeper.sweepOrphans()

        assertFalse("the shared staging copy is gone", shared.exists())
        assertFalse("the voicenote staging copy is gone too", voiceNote.exists())
    }

    /** Exemption (c)'s session half: a parked session's source file (the
     *  24h sweep's own exemption set) stays until the session is gone,
     *  row or no row. */
    @Test
    fun `a parked session's file stays`() = runTest {
        val clip = stage("shared_1765773000006_dad0face.opus")
        seedSession("task-parked", clip.absolutePath)
        val orphanSweeper = lawSweeper()

        orphanSweeper.sweepOrphans()

        assertTrue("the parked session still resumes from this file", clip.exists())
    }

    // ---- The pass's time, on the virtual clock (fake DAOs: the whole pass
    // completes inside runCurrent, so no assertion waits real time).

    /** STORY 6's (d): the pass never runs closer than the grace to the
     *  deletion that armed it, and takes the orphan the moment it does. */
    @Test
    fun `the pass takes the orphan exactly at the grace`() = runTest {
        val orphan = stage("shared_1765773000007_0ddba11e.opus")
        val orphanSweeper = timeSweeper(backgroundScope)

        orphanSweeper.scheduleAfterRowDeletion()
        advanceTimeBy(StagedAudioOrphanSweeper.ORPHAN_SWEEP_GRACE_MS - 1)
        runCurrent()
        assertEquals("the pass never runs closer than the grace to its arm", 0, passRuns)
        assertTrue(orphan.exists())

        advanceTimeBy(1)
        runCurrent()
        assertEquals("the pass ran once the grace elapsed", 1, passRuns)
        assertFalse("the orphaned copy is gone", orphan.exists())
    }

    /** STORY (d)'s debounce half: a second deletion inside the grace
     *  re-arms the pending pass, so the pass stays at least one grace
     *  after the LAST deletion. */
    @Test
    fun `a new deletion re-arms the pending pass`() = runTest {
        val orphan = stage("shared_1765773000008_1eadbeef.opus")
        val orphanSweeper = timeSweeper(backgroundScope)

        orphanSweeper.scheduleAfterRowDeletion()
        advanceTimeBy(StagedAudioOrphanSweeper.ORPHAN_SWEEP_GRACE_MS - 1)
        orphanSweeper.scheduleAfterRowDeletion()
        advanceTimeBy(StagedAudioOrphanSweeper.ORPHAN_SWEEP_GRACE_MS - 1)
        runCurrent()
        assertEquals("the re-arm restarted the grace clock", 0, passRuns)
        assertTrue(orphan.exists())

        advanceTimeBy(1)
        runCurrent()
        assertEquals("the pass ran after the re-armed grace", 1, passRuns)
        assertFalse(orphan.exists())
    }

    /** The startup arm: the same grace and the same pass (a file orphaned
     *  while the process was dead waits one grace from the start). */
    @Test
    fun `the startup arm runs the same pass after the same grace`() = runTest {
        val orphan = stage("shared_1765773000009_2badcafe.opus")
        val orphanSweeper = timeSweeper(backgroundScope)

        orphanSweeper.scheduleAtStartup()
        advanceTimeBy(StagedAudioOrphanSweeper.ORPHAN_SWEEP_GRACE_MS - 1)
        runCurrent()
        assertEquals(0, passRuns)
        assertTrue(orphan.exists())

        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, passRuns)
        assertFalse(orphan.exists())
    }
}
