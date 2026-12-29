package com.antivocale.app.util

import android.app.ActivityManager.RunningAppProcessInfo as Rapi
import android.app.ApplicationExitInfo
import com.antivocale.app.util.NativeCrashDetector.DeathLiveness
import com.antivocale.app.util.NativeCrashDetector.ExitRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1364: pins the pure silent-death liveness classifier and the report
 * builder. Working (foreground or foreground-service importance, or a run in
 * flight), cached idle (cached-band importance with no positive run evidence)
 * and unknown must land in three DISTINCT carrier types, because Crashlytics
 * groups non-fatals by exception type, and the dashboard must count the
 * harmful class without opening events. Pure JVM: constants inline, no
 * platform objects. [reports] mirrors the exact composition production uses
 * (full window for the evidence scan, unreported list for the reports).
 */
class NativeCrashDetectorDeathLivenessTest {

    private val lowMem = ApplicationExitInfo.REASON_LOW_MEMORY
    private val signaled = ApplicationExitInfo.REASON_SIGNALED
    private val native = ApplicationExitInfo.REASON_CRASH_NATIVE
    private val other = ApplicationExitInfo.REASON_OTHER

    private fun record(
        reason: Int,
        ts: Long,
        description: String? = null,
        importance: Int = 0,
        pssKb: Long = 0L,
        rssKb: Long = 0L,
    ) = ExitRecord(reason, ts, description, importance, pssKb, rssKb)

    private fun reports(
        vararg records: ExitRecord,
        heartbeatMs: Long? = null,
        lastReportedTs: Long = 0L,
    ): List<Throwable> {
        val window = records.toList()
        return NativeCrashDetector.deathReports(
            window,
            NativeCrashDetector.unreported(window, lastReportedTs),
            heartbeatMs,
        )
    }

    private fun livenessOf(vararg reports: Throwable): List<DeathLiveness> = reports.map {
        when (it) {
            is NativeCrashDetector.SilentDeathWorkingProcess -> DeathLiveness.WORKING
            is NativeCrashDetector.SilentDeathCachedIdleProcess -> DeathLiveness.CACHED_IDLE
            is NativeCrashDetector.SilentDeathUnknownLiveness -> DeathLiveness.UNKNOWN
            else -> throw AssertionError("unexpected carrier type ${it.javaClass}")
        }
    }

    @Test
    fun `foreground-service importance is working, per reason`() {
        listOf(signaled, lowMem, native).forEach { reason ->
            val reports = reports(
                record(reason, 100L, "PowerKeeper", importance = Rapi.IMPORTANCE_FOREGROUND_SERVICE))
            assertEquals(listOf(DeathLiveness.WORKING), livenessOf(*reports.toTypedArray()))
            val message = reports.single().message!!
            assertTrue("reason missing: $message", message.contains(": SIGNALED") ||
                message.contains(": LOW_MEMORY") || message.contains(": CRASH_NATIVE"))
            assertTrue(message.contains("importance=125"))
            assertTrue(message.contains("run=unknown"))
        }
    }

    @Test
    fun `memory-limiter reason keeps its closed token in the working label`() {
        val reports = reports(
            record(other, 100L, "MemoryLimiter:AnonSwap", importance = Rapi.IMPORTANCE_FOREGROUND))
        val message = reports.single().message!!
        assertTrue(message.startsWith("Silent process death (working): MEMORY_LIMITER"))
        assertFalse("raw description must not leak", message.contains("AnonSwap"))
    }

    @Test
    fun `cached-band importance with no run evidence is cached idle, per reason`() {
        listOf(signaled, lowMem, native).forEach { reason ->
            val reports = reports(
                record(reason, 100L, "PowerKeeper", importance = Rapi.IMPORTANCE_CACHED, pssKb = 45000L, rssKb = 52000L))
            assertEquals(listOf(DeathLiveness.CACHED_IDLE), livenessOf(*reports.toTypedArray()))
            val message = reports.single().message!!
            assertTrue(message.startsWith("Silent process death (cached idle):"))
            assertTrue(message.contains("importance=400"))
            assertTrue(message.contains("pss=45000kB"))
            assertTrue(message.contains("rss=52000kB"))
            assertTrue(message.contains("run=unknown"))
        }
        // The fourth reportable reason rides the closed description literal.
        val reports = reports(
            record(other, 100L, "MemoryLimiter:AnonSwap", importance = Rapi.IMPORTANCE_CACHED))
        assertEquals(listOf(DeathLiveness.CACHED_IDLE), livenessOf(*reports.toTypedArray()))
        assertTrue(reports.single().message!!.startsWith("Silent process death (cached idle): MEMORY_LIMITER"))
    }

    @Test
    fun `middle importance bands and gone stay unknown`() {
        listOf(
            Rapi.IMPORTANCE_VISIBLE,
            Rapi.IMPORTANCE_PERCEPTIBLE,
            Rapi.IMPORTANCE_SERVICE,
            Rapi.IMPORTANCE_TOP_SLEEPING,
            Rapi.IMPORTANCE_CANT_SAVE_STATE,
            Rapi.IMPORTANCE_GONE,
            0,
        ).forEach { importance ->
            val reports = reports(record(signaled, 100L, importance = importance))
            assertEquals("importance=$importance", listOf(DeathLiveness.UNKNOWN), livenessOf(*reports.toTypedArray()))
            assertTrue(reports.single().message!!.startsWith("Silent process death (liveness unknown):"))
        }
    }

    @Test
    fun `a run in flight upgrades a cached-band death to working`() {
        val reports = reports(record(lowMem, 200L, importance = Rapi.IMPORTANCE_CACHED), heartbeatMs = 150L)
        assertEquals(listOf(DeathLiveness.WORKING), livenessOf(*reports.toTypedArray()))
        val message = reports.single().message!!
        assertTrue(message.contains("run=in-flight"))
        assertTrue(message.contains("importance=400"))
    }

    @Test
    fun `only the first death at or after the heartbeat tick owns the run evidence`() {
        // Platform order is newest-first; the tick at 150 sits between ts=100 and ts=200.
        val reports = reports(
            record(signaled, 300L, importance = Rapi.IMPORTANCE_SERVICE), // newer than the run
            record(signaled, 200L, importance = Rapi.IMPORTANCE_CACHED),  // owns the heartbeat
            record(signaled, 100L, importance = Rapi.IMPORTANCE_CACHED),  // before the run
            heartbeatMs = 150L,
        )
        // Oldest first: ts=100 cached idle, ts=200 working (in flight), ts=300 unknown.
        assertEquals(
            listOf(DeathLiveness.CACHED_IDLE, DeathLiveness.WORKING, DeathLiveness.UNKNOWN),
            livenessOf(*reports.toTypedArray()),
        )
        assertTrue(reports[0].message!!.contains("run=unknown"))
        assertTrue(reports[1].message!!.contains("run=in-flight"))
        assertTrue(reports[2].message!!.contains("run=unknown"))
    }

    @Test
    fun `a heartbeat newer than every death owns nothing`() {
        val reports = reports(record(lowMem, 100L, importance = Rapi.IMPORTANCE_CACHED), heartbeatMs = 999L)
        assertEquals(listOf(DeathLiveness.CACHED_IDLE), livenessOf(*reports.toTypedArray()))
        assertTrue(reports.single().message!!.contains("run=unknown"))
    }

    @Test
    fun `the mark filters already-reported deaths and the order stays oldest first`() {
        val reports = reports(
            record(signaled, 300L, importance = Rapi.IMPORTANCE_CACHED),
            record(signaled, 100L, importance = Rapi.IMPORTANCE_CACHED),
            record(signaled, 200L, importance = Rapi.IMPORTANCE_CACHED),
            lastReportedTs = 100L,
        )
        assertEquals(listOf(DeathLiveness.CACHED_IDLE, DeathLiveness.CACHED_IDLE), livenessOf(*reports.toTypedArray()))
        assertTrue(reports[0].message!!.contains("at 200"))
        assertTrue(reports[1].message!!.contains("at 300"))
    }

    @Test
    fun `non-reportable reasons never produce a report`() {
        val reports = reports(
            record(ApplicationExitInfo.REASON_ANR, 100L, importance = Rapi.IMPORTANCE_CACHED),
            record(ApplicationExitInfo.REASON_USER_REQUESTED, 200L, importance = Rapi.IMPORTANCE_CACHED),
        )
        assertTrue(reports.isEmpty())
    }

    @Test
    fun `the three carriers are three distinct classes`() {
        val classes = listOf(
            NativeCrashDetector.SilentDeathWorkingProcess::class.java,
            NativeCrashDetector.SilentDeathCachedIdleProcess::class.java,
            NativeCrashDetector.SilentDeathUnknownLiveness::class.java,
        )
        assertEquals(classes.size, classes.distinct().size)
    }

    @Test
    fun `the raw platform description never reaches the message`() {
        val reports = reports(
            record(signaled, 100L, "OEM killer said something verbose", importance = Rapi.IMPORTANCE_CACHED))
        assertFalse(reports.single().message!!.contains("OEM killer"))
        assertFalse(reports.single().message!!.contains("verbose"))
    }
}
