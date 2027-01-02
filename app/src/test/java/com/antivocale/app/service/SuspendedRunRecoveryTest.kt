package com.antivocale.app.service

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.data.local.AppDatabase
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.data.local.FailureContextJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * TASK-684 (GH #109): the cold-start recovery pass end to end: rows in, the
 * classifier's verdict out, the honest close on every row, the notification
 * with the re-run only for the proven suspension. The exit record is injected
 * through Robolectric's ShadowActivityManager (the only way to rehearse a
 * process death inside a live process).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class SuspendedRunRecoveryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private lateinit var dao: LogDao
    private lateinit var sessionDao: com.antivocale.app.data.local.SessionDao

    /** TASK-1419: this class arms the decode marker and drives the sweep itself; see the rule. */
    @get:Rule
    val startupSweepBarrier = com.antivocale.app.testing.StartupSweepBarrierRule()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.logDao()
        sessionDao = db.sessionDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun insert(taskId: String, status: String) {
        dao.insert(LogEntity(
            id = "id-$taskId", timestamp = 1L, taskId = taskId,
            type = "AUDIO", status = status, filePath = "/shared_audio/long.wav",
            prompt = "", sourcePackageName = "org.telegram.messenger",
        ))
    }

    /** Injects the previous process's death as the exit-info API would report it. */
    private fun death(reason: Int, timestampMs: Long) {
        val am = context.getSystemService(ActivityManager::class.java)
        Shadows.shadowOf(am).addApplicationExitInfo(
            org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setReason(reason)
                .setTimestamp(timestampMs)
                .setDescription("OEM killer")
                .build())
    }

    private fun shadowNotificationManager() =
        Shadows.shadowOf(context.getSystemService(android.app.NotificationManager::class.java))

    @Test
    fun `a proven suspension closes honestly with marker and notification`() = runBlocking {
        insert("run-1", "PROCESSING")
        insert("queued-1", "QUEUED")
        RunHeartbeat.touch(context, "run-1")
        // The death sits far in the future of the seeded tick only to keep the
        // fixture inside one clock read: the classifier sees exactly the real
        // shape, a heartbeat silent long before the death.
        death(ApplicationExitInfo.REASON_SIGNALED,
            System.currentTimeMillis() + 10 * SuspendedRunClassifier.SUSPENDED_MIN_GAP_MS)

        SuspendedRunRecovery.closeInterruptedRuns(context, dao, sessionDao, wasOOMCrash = false)

        val suspended = dao.getByTaskId("run-1")!!
        assertEquals("ERROR", suspended.status)
        assertNotNull(suspended.errorMessage)
        val failure = FailureContextJson.fromJson(suspended.failureContext)!!
        assertEquals(SuspendedRunRecovery.SUSPENDED_ERROR_CLASS, failure.errorClass)
        assertNotNull(failure.suspendedMs)
        // The queued row never ticked: it can only be interrupted.
        val queued = dao.getByTaskId("queued-1")!!
        assertEquals("ERROR", queued.status)
        assertEquals("Interrupted by app restart", queued.errorMessage)
        assertNull(queued.failureContext)
        // Single-use evidence consumed; the honest notification is up.
        assertNull(RunHeartbeat.read(context))
        val posted = shadowNotificationManager()
            .getNotification(SuspendedRunRecovery.NOTIFICATION_ID)
        assertNotNull("the suspension notification must be posted", posted)
        // TASK-684: the queued row IS the generic batch (sweep rowcount 1);
        // the quiet summary is up too, carrying the exact count.
        val summary = shadowNotificationManager()
            .getNotification(SuspendedRunRecovery.INTERRUPTED_NOTIFICATION_ID)
        assertNotNull("the interrupted-runs summary must be posted", summary)
        assertTrue(summary.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString().contains("1"))
    }

    @Test
    fun `a fresh heartbeat at death is no suspension, the 2026-09-25 class`() = runBlocking {
        insert("run-1", "PROCESSING")
        RunHeartbeat.touch(context, "run-1")
        death(ApplicationExitInfo.REASON_SIGNALED,
            System.currentTimeMillis() + RunHeartbeat.TICK_MS)

        SuspendedRunRecovery.closeInterruptedRuns(context, dao, sessionDao, wasOOMCrash = false)

        // Alive when killed: honest generic close, no suspension claim, no
        // suspension notification, no marker. The generic class DOES get its
        // quiet summary: on by default (the preference gates it).
        val row = dao.getByTaskId("run-1")!!
        assertEquals("ERROR", row.status)
        assertEquals("Interrupted by app restart", row.errorMessage)
        assertNull(row.failureContext)
        assertNull("no suspension notification may be posted", shadowNotificationManager()
            .getNotification(SuspendedRunRecovery.NOTIFICATION_ID))
        assertNotNull("the generic interrupted summary is on by default", shadowNotificationManager()
            .getNotification(SuspendedRunRecovery.INTERRUPTED_NOTIFICATION_ID))
    }

    @Test
    fun `the generic summary respects the user opt-out without touching the close`() = runBlocking {
        insert("run-1", "PROCESSING")
        RunHeartbeat.touch(context, "run-1")
        death(ApplicationExitInfo.REASON_SIGNALED,
            System.currentTimeMillis() + RunHeartbeat.TICK_MS)

        SuspendedRunRecovery.closeInterruptedRuns(
            context, dao, sessionDao, wasOOMCrash = false, notifyGenericInterrupted = false)

        // The opt-out silences only the summary: every row still closes.
        val row = dao.getByTaskId("run-1")!!
        assertEquals("ERROR", row.status)
        assertEquals("Interrupted by app restart", row.errorMessage)
        assertNull(shadowNotificationManager()
            .getNotification(SuspendedRunRecovery.INTERRUPTED_NOTIFICATION_ID))
    }

    @Test
    fun `no heartbeat means no label even with a death on record`() = runBlocking {
        insert("run-1", "PROCESSING")
        death(ApplicationExitInfo.REASON_SIGNALED,
            System.currentTimeMillis() + 10 * SuspendedRunClassifier.SUSPENDED_MIN_GAP_MS)

        SuspendedRunRecovery.closeInterruptedRuns(context, dao, sessionDao, wasOOMCrash = false)

        val row = dao.getByTaskId("run-1")!!
        assertEquals("ERROR", row.status)
        assertEquals("Interrupted by app restart", row.errorMessage)
        assertNull(row.failureContext)
    }

    @Test
    fun `the OOM crash variant keeps its advice reason`() = runBlocking {
        insert("run-1", "PROCESSING")
        death(ApplicationExitInfo.REASON_LOW_MEMORY,
            System.currentTimeMillis() + 10 * SuspendedRunClassifier.SUSPENDED_MIN_GAP_MS)

        SuspendedRunRecovery.closeInterruptedRuns(context, dao, sessionDao, wasOOMCrash = true)

        // NativeCrashDetector's lineage wins: the OOM advice, not a suspension.
        val row = dao.getByTaskId("run-1")!!
        assertEquals("ERROR", row.status)
        assertTrue(row.errorMessage!!.startsWith("Interrupted by app restart: out of memory"))
        assertNull(row.failureContext)
    }

    @Test
    fun `a clean cold start with no orphans posts nothing and touches nothing`() = runBlocking {
        SuspendedRunRecovery.closeInterruptedRuns(context, dao, sessionDao, wasOOMCrash = false)
        assertEquals(0, dao.getNonTerminal().size)
        assertNull("no suspension notification may be posted", shadowNotificationManager()
            .getNotification(SuspendedRunRecovery.NOTIFICATION_ID))
        assertNull("an empty batch posts no summary", shadowNotificationManager()
            .getNotification(SuspendedRunRecovery.INTERRUPTED_NOTIFICATION_ID))
    }

    /**
     * TASK-1037 (GH #190) phase 3: a row owning an ACTIVE session is PARKED,
     * not closed: the session becomes PAUSED_SYSTEM, the row becomes PAUSED
     * (which the generic sweep then skips), the crash counter counts the
     * native-crash verdict, and the paused notification carries the Resume
     * action instead of the suspension notice.
     */
    @Test
    fun `a session row is parked PAUSED_SYSTEM with the verdict and survives the sweep`() = runBlocking {
        insert("sess-1", "PROCESSING")
        insert("plain", "PROCESSING")
        sessionDao.upsertSession(com.antivocale.app.data.local.TranscriptionSessionEntity(
            taskId = "sess-1",
            filePath = "/shared_audio/long.wav", fileSizeBytes = 1L, fileMtimeMs = 1L,
            backendId = "whisper", modelPath = "/models/whisper",
            source = "share", state = com.antivocale.app.data.local.TranscriptionSessionEntity.STATE_ACTIVE,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
        RunHeartbeat.touch(context, "sess-1")
        death(ApplicationExitInfo.REASON_CRASH_NATIVE,
            System.currentTimeMillis() + 10 * SuspendedRunClassifier.SUSPENDED_MIN_GAP_MS)

        SuspendedRunRecovery.closeInterruptedRuns(context, dao, sessionDao, wasOOMCrash = false)

        // The session row: parked, verdict recorded, the crash counter armed.
        val parked = sessionDao.getSession("sess-1")!!
        assertEquals(com.antivocale.app.data.local.TranscriptionSessionEntity.STATE_PAUSED_SYSTEM,
            parked.state)
        assertEquals(1, parked.crashAtOffsetCount)
        // The log row: PAUSED with the cause, not ERROR.
        val row = dao.getByTaskId("sess-1")!!
        assertEquals("PAUSED", row.status)
        assertNotNull(row.errorMessage)
        // The generic sweep closed the plain row and skipped the parked one.
        assertEquals("ERROR", dao.getByTaskId("plain")?.status)
        // The paused notification carries the Resume action (one paused session).
        val paused = shadowNotificationManager()
            .getNotification(ResultNotificationFactory.PAUSED_SESSION_NOTIFICATION_ID)
        assertNotNull(paused)
    }

    // ---- TASK-1409 B2 (criterion 3): the TinyASR set-aside arm ----

    private val tinyasrPackDir: String
        get() = java.io.File(context.filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath

    private suspend fun insertTinyAsrSession(taskId: String) {
        dao.insert(LogEntity(
            id = "id-$taskId", timestamp = 1L, taskId = taskId,
            type = "AUDIO", status = "PROCESSING", filePath = "/shared_audio/long.wav",
            prompt = "", sourcePackageName = "org.telegram.messenger",
        ))
        sessionDao.upsertSession(com.antivocale.app.data.local.TranscriptionSessionEntity(
            taskId = taskId,
            filePath = "/shared_audio/long.wav", fileSizeBytes = 1L, fileMtimeMs = 1L,
            backendId = "tinyasr", modelPath = tinyasrPackDir,
            source = "share", state = com.antivocale.app.data.local.TranscriptionSessionEntity.STATE_ACTIVE,
            createdAtMs = 1L, updatedAtMs = 1L,
        ))
    }

    @Test
    fun `a native crash on a tinyasr run sets the pack aside with the specific cause`() = runBlocking {
        insertTinyAsrSession("tiny-1")
        RunHeartbeat.touch(context, "tiny-1")
        RunHeartbeat.stampDecodeIdentity(context, "tinyasr", tinyasrPackDir)
        death(ApplicationExitInfo.REASON_CRASH_NATIVE,
            System.currentTimeMillis() + 10 * SuspendedRunClassifier.SUSPENDED_MIN_GAP_MS)

        SuspendedRunRecovery.closeInterruptedRuns(context, dao, sessionDao, wasOOMCrash = false)

        // The pack is set aside: the second note after the crash cannot
        // reload it (the crash-loop guard).
        assertTrue("the decoding pack must be set aside",
            com.antivocale.app.transcription.TinyAsrPackQuarantine.isQuarantined(context, tinyasrPackDir))
        // The parked session carries the SPECIFIC cause (what happened, how
        // to retry), not the generic native-crash line.
        val row = dao.getByTaskId("tiny-1")!!
        assertEquals("PAUSED", row.status)
        assertEquals(context.getString(com.antivocale.app.R.string.session_park_cause_tinyasr_crash),
            row.errorMessage)
    }

    @Test
    fun `a low-memory kill on a tinyasr run sets nothing aside`() = runBlocking {
        insertTinyAsrSession("tiny-lmk")
        RunHeartbeat.touch(context, "tiny-lmk")
        RunHeartbeat.stampDecodeIdentity(context, "tinyasr", tinyasrPackDir)
        // The memory kill is MemoryKillStartupCheck's class: the pack is not
        // the suspect and must keep loading.
        death(ApplicationExitInfo.REASON_LOW_MEMORY,
            System.currentTimeMillis() + 10 * SuspendedRunClassifier.SUSPENDED_MIN_GAP_MS)

        SuspendedRunRecovery.closeInterruptedRuns(context, dao, sessionDao, wasOOMCrash = false)

        assertFalse("a low-memory kill never sets a pack aside",
            com.antivocale.app.transcription.TinyAsrPackQuarantine.isQuarantined(context, tinyasrPackDir))
        // The session still parks (the native-crash lineage owns the close),
        // with the generic cause.
        val row = dao.getByTaskId("tiny-lmk")!!
        assertEquals("PAUSED", row.status)
        assertEquals(context.getString(com.antivocale.app.R.string.session_park_cause_native_crash),
            row.errorMessage)
    }

    @Test
    fun `the debug simulation marker drives the same arm without a real death`() = runBlocking {
        insertTinyAsrSession("tiny-sim")
        RunHeartbeat.touch(context, "tiny-sim")
        com.antivocale.app.transcription.TinyAsrPackQuarantine
            .simulateNativeCrash(context, tinyasrPackDir)

        SuspendedRunRecovery.closeInterruptedRuns(context, dao, sessionDao, wasOOMCrash = false)

        assertTrue("the simulated marker sets the pack aside",
            com.antivocale.app.transcription.TinyAsrPackQuarantine.isQuarantined(context, tinyasrPackDir))
        val row = dao.getByTaskId("tiny-sim")!!
        assertEquals("the specific cause rides the simulated arm too",
            context.getString(com.antivocale.app.R.string.session_park_cause_tinyasr_crash),
            row.errorMessage)
    }

    // ---- TASK-1409 B2-fix2 (rule B/C): attribution and surfacing ----

    @Test
    fun `a marker without a task heartbeat still attributes an Open Transcribe crash`() = runBlocking {
        // The OT service never ticks a run heartbeat; only the native-call
        // marker survives the death. The sweep must decide on the MARKER.
        insert("ot-1", "PROCESSING")
        RunHeartbeat.stampDecodeIdentity(context, "tinyasr", tinyasrPackDir)
        death(ApplicationExitInfo.REASON_CRASH_NATIVE,
            System.currentTimeMillis() + 2 * RunHeartbeat.TICK_MS)

        SuspendedRunRecovery.closeInterruptedRuns(context, dao, sessionDao, wasOOMCrash = false)

        assertTrue("the OT crash sets the pack aside (read: the marker, not the heartbeat)",
            com.antivocale.app.transcription.TinyAsrPackQuarantine.isQuarantined(context, tinyasrPackDir))
        assertEquals("this launch's sweep outcome feeds the startup dialog",
            tinyasrPackDir, SuspendedRunRecovery.lastLaunchCrashSetAsideDir)
        // Single-use evidence: the consumed marker cannot re-theme a later
        // cold start.
        assertNull(RunHeartbeat.readDecodeIdentity(context))
    }

    @Test
    fun `SIGNALED with SIGABRT and a marker counts as a native crash`() = runBlocking {
        insert("abort-1", "PROCESSING")
        RunHeartbeat.touch(context, "abort-1")
        RunHeartbeat.stampDecodeIdentity(context, "tinyasr", tinyasrPackDir)
        val am = context.getSystemService(ActivityManager::class.java)
        Shadows.shadowOf(am).addApplicationExitInfo(
            org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setReason(ApplicationExitInfo.REASON_SIGNALED)
                .setStatus(android.system.OsConstants.SIGABRT)
                .setTimestamp(System.currentTimeMillis() + RunHeartbeat.TICK_MS)
                .setDescription("abort")
                .build())

        SuspendedRunRecovery.closeInterruptedRuns(context, dao, sessionDao, wasOOMCrash = false)

        assertTrue("abort() surfaced as the signaled pair still sets the pack aside",
            com.antivocale.app.transcription.TinyAsrPackQuarantine.isQuarantined(context, tinyasrPackDir))
        val row = dao.getByTaskId("abort-1")!!
        assertEquals("the crash row carries its own error class",
            SuspendedRunRecovery.TINYASR_CRASH_ERROR_CLASS,
            FailureContextJson.fromJson(row.failureContext)!!.errorClass)
    }

    @Test
    fun `a plain signal or another engine's marker never sets a pack aside`() = runBlocking {
        insert("spk-1", "PROCESSING")
        RunHeartbeat.touch(context, "spk-1")
        // A sherpa speaker pass left this marker: the wrong engine.
        RunHeartbeat.stampDecodeIdentity(context, "whisper", "/models/whisper")
        death(ApplicationExitInfo.REASON_SIGNALED,
            System.currentTimeMillis() + RunHeartbeat.TICK_MS)

        SuspendedRunRecovery.closeInterruptedRuns(context, dao, sessionDao, wasOOMCrash = false)

        assertFalse("another engine's marker is not a tinyasr attribution",
            com.antivocale.app.transcription.TinyAsrPackQuarantine.isQuarantined(context, tinyasrPackDir))
        assertNull("no set-aside outcome for the dialog",
            SuspendedRunRecovery.lastLaunchCrashSetAsideDir)
    }

    @Test
    fun `a parked session gets no crash Retranscribe notification on top of the paused one`() = runBlocking {
        // The attributed run owns an ACTIVE session: the park arm writes
        // the specific cause and the Resume action; the crash row's
        // Retranscribe notification must NOT stack on top of it.
        insertTinyAsrSession("parked-crash")
        RunHeartbeat.touch(context, "parked-crash")
        RunHeartbeat.stampDecodeIdentity(context, "tinyasr", tinyasrPackDir)
        death(ApplicationExitInfo.REASON_CRASH_NATIVE,
            System.currentTimeMillis() + 2 * RunHeartbeat.TICK_MS)

        SuspendedRunRecovery.closeInterruptedRuns(context, dao, sessionDao, wasOOMCrash = false)

        assertTrue(com.antivocale.app.transcription.TinyAsrPackQuarantine
            .isQuarantined(context, tinyasrPackDir))
        val row = dao.getByTaskId("parked-crash")!!
        assertEquals("the parked surface owns the row", "PAUSED", row.status)
        assertNull("no crash Retranscribe notification beside the paused one",
            shadowNotificationManager().getNotification(SuspendedRunRecovery.NOTIFICATION_ID))
        assertNotNull("the paused notification with Resume is up",
            shadowNotificationManager()
                .getNotification(ResultNotificationFactory.PAUSED_SESSION_NOTIFICATION_ID))
    }

    @Test
    fun `a task start erases the previous decode identity`() = runBlocking {
        // Code review round (criterion 3): touch preserves the keys while
        // ticking, so a task that dies before its own load would inherit
        // the previous task's identity; clearDecodeIdentity at task start
        // is the erase.
        RunHeartbeat.stampDecodeIdentity(context, "tinyasr", "/some/pack")
        RunHeartbeat.clearDecodeIdentity(context)
        val snap = RunHeartbeat.read(context)
        // No run in flight: the read answers null and carries nothing.
        assertNull(snap?.decodeBackendId)
        assertNull(snap?.decodePackDir)
    }

    @Test
    fun `a marker armed while the sweep runs survives its terminal clear`() = runBlocking {
        // TASK-1419: the startup sweep's terminal clear must consume only
        // the evidence the sweep READ. The race is made deterministic here:
        // the sweep parks inside its first DAO read (AFTER its marker read,
        // BEFORE its terminal clear), a native section arms a fresh marker
        // in that window, and the sweep must leave it armed. The blind
        // clear this test replaced erased the fresh marker exactly where
        // the app-under-test's own onCreate sweep erased test stamps in
        // the full battery (RunHeartbeatTest's decode-marker test and this
        // class's SIGABRT arm, observed twice each).
        val sweepReachedDao = CompletableDeferred<Unit>()
        val releaseSweep = CompletableDeferred<Unit>()
        val parkingDao = object : LogDao by dao {
            override suspend fun getNonTerminal(): List<LogEntity> {
                sweepReachedDao.complete(Unit)
                releaseSweep.await()
                return dao.getNonTerminal()
            }
        }
        val sweep = launch {
            SuspendedRunRecovery.closeInterruptedRuns(
                context, parkingDao, sessionDao, wasOOMCrash = false)
        }
        sweepReachedDao.await()
        // The sweep has already read the decode marker (absent). A native
        // section arming NOW is fresh evidence the sweep never saw.
        RunHeartbeat.stampDecodeIdentity(context, "tinyasr", "/fresh/pack")
        releaseSweep.complete(Unit)
        sweep.join()

        val marker = RunHeartbeat.readDecodeIdentity(context)
        assertEquals("the fresh marker survives the sweep's terminal clear",
            "/fresh/pack", marker?.decodePackDir)
    }
}
