package com.antivocale.app.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import com.antivocale.app.testing.await
import com.antivocale.app.util.AppNotificationChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

/**
 * TASK-1051: the repair service owns its MODEL_REPAIR channel.
 *
 * The Android 16 Vivo report (CannotPostForegroundServiceNotificationException)
 * matched the one architectural hole a notification rejection can come from:
 * the RECEIVER's post() was the only creator of the channel, so the service
 * could reach startForeground with an unregistered channel id (a plain
 * notify() drops silently; startForeground throws). The tests pin the two
 * halves of the fix through the ACTION_CANCEL arm, which reaches
 * startForegroundCompat without touching the injected repairer or scope
 * (this cancel arm needs no seam: it is null-safe on both; the normal-arm
 * rejection tests and the completion-lane tests below install one, through
 * install).
 *
 * The rejection arm mirrors the TASK-1030/TASK-1014 discipline: retry once
 * with the minimal form, then stop inside the fgRequired window instead of
 * leaving a doomed expectation to the system's timeout crash.
 */
@RunWith(RobolectricTestRunner::class)
class WipedImportRepairServiceForegroundTest {

    @Test
    fun `the service registers the channel before the foreground start`() {
        val service = Robolectric.buildService(WipedImportRepairService::class.java).create().get()
        val nm = service.getSystemService(NotificationManager::class.java)
        // The hole the crash report exposed: with no prior receiver post,
        // the channel does not exist when the service starts.
        assertNull("precondition: no prior receiver post created the channel",
            nm.getNotificationChannel(AppNotificationChannel.MODEL_REPAIR.id))
        val attempts = mutableListOf<Notification>()
        service.foregroundStart = {
            // The order IS the fix: the channel must already be registered
            // when the foreground call is made, not just by the end.
            assertNotNull("the channel must exist BEFORE the foreground start",
                nm.getNotificationChannel(AppNotificationChannel.MODEL_REPAIR.id))
            attempts += it
        }

        service.onStartCommand(
            Intent(service, WipedImportRepairService::class.java)
                .setAction(WipedImportRepairService.ACTION_CANCEL), 0, 1)

        assertEquals("the foreground start ran exactly once", 1, attempts.size)
    }

    @Test
    fun `a rejected start retries the minimal form once and then stops itself`() {
        val service = Robolectric.buildService(WipedImportRepairService::class.java).create().get()
        val attempts = mutableListOf<Notification>()
        service.foregroundStart = { n ->
            attempts += n
            throw RuntimeException("simulated notification rejection")
        }

        service.onStartCommand(
            Intent(service, WipedImportRepairService::class.java)
                .setAction(WipedImportRepairService.ACTION_CANCEL), 0, 1)

        assertEquals("full form first, then exactly one minimal retry", 2, attempts.size)
        assertEquals("the retry is the minimal title-only form",
            service.getString(com.antivocale.app.R.string.wiped_imports_progress_title),
            attempts[1].extras.getCharSequence(Notification.EXTRA_TITLE))
        assertNull("the minimal form carries no actions", attempts[1].actions)
        assertTrue(
            "a twice-rejected start must stop inside the fgRequired window",
            Shadows.shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `a twice-rejected start on the normal arm never launches the repair`() {
        val service = Robolectric.buildService(WipedImportRepairService::class.java).create().get()
        service.foregroundStart = { throw RuntimeException("simulated notification rejection") }
        // The repair must not start into a service the helper just stopped
        // (the ragged-edge finding): a mock proves the negative, and a fake
        // scope makes a regression (the launch running anyway) observable
        // synchronously instead of on Hilt's real application scope.
        val repairer = io.mockk.mockk<com.antivocale.app.data.ExternalImportRepairer>(relaxed = true)
        install(service, repairer)

        service.onStartCommand(
            Intent(service, WipedImportRepairService::class.java), 0, 1)

        io.mockk.coVerify(exactly = 0, timeout = 1_000) { repairer.repairAll() }
        assertTrue(
            "the twice-rejected normal arm must leave the service stopped",
            Shadows.shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `one rejection then a successful minimal retry proceeds with the repair`() {
        val service = Robolectric.buildService(WipedImportRepairService::class.java).create().get()
        val attempts = mutableListOf<Notification>()
        service.foregroundStart = { n ->
            attempts += n
            if (attempts.size == 1) throw RuntimeException("simulated notification rejection")
        }
        val repairer = io.mockk.mockk<com.antivocale.app.data.ExternalImportRepairer>(relaxed = true)
        install(service, repairer)

        service.onStartCommand(
            Intent(service, WipedImportRepairService::class.java), 0, 1)

        assertEquals("the full form was rejected, the minimal retry accepted", 2, attempts.size)
        assertEquals("the second attempt is the minimal title-only form",
            service.getString(com.antivocale.app.R.string.wiped_imports_progress_title),
            attempts[1].extras.getCharSequence(Notification.EXTRA_TITLE))
        io.mockk.coVerify(exactly = 1, timeout = 1_000) { repairer.repairAll() }
        // No stopped-state assert here, on purpose: with the Unconfined fake
        // scope the instant mock repair COMPLETES inside onStartCommand and
        // the service then stops itself honestly. The pin is the recovered
        // start PROCEEDING (two attempts, minimal form, repair launched);
        // the twice-rejected stop is pinned by the previous test.
    }

    /** Installs the collaborators the completion lane needs (the same
     *  reflection-injection seam the rejection tests above use), so the
     *  stop-mode pins can drive a full repair through onStartCommand. The
     *  fake scope is registered for the @After cleanup, so a red before a
     *  test's own cancellation cannot park a coroutine past the method. */
    private fun install(
        service: WipedImportRepairService,
        repairer: com.antivocale.app.data.ExternalImportRepairer,
    ) {
        val f = service.javaClass.getDeclaredField("repairer")
        f.isAccessible = true
        f.set(service, repairer)
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.Unconfined + kotlinx.coroutines.Job())
        installedScopes += scope
        val sf = service.javaClass.getDeclaredField("applicationScope")
        sf.isAccessible = true
        sf.set(service, scope)
    }

    /** The fake scopes install() built, one per test: cancelled after each
     *  method so the failure path (an await timing out before onTimeout
     *  cancels the repair) leaves no parked coroutine for the rest of the
     *  JVM run; on the green path the scopes are already complete and the
     *  cancel is a no-op. */
    private val installedScopes = mutableListOf<CoroutineScope>()

    @org.junit.After
    fun cancelInstalledScopes() {
        installedScopes.forEach { it.cancel() }
        installedScopes.clear()
    }

    /** Waits for the OUTCOME post and pins the outcome arms' stop shape.
     *  The wait targets the post, not the stop: postOutcome runs after the
     *  stopForeground call on the completion lane (which rides
     *  Dispatchers.IO; the launch argument overrides the fake scope's
     *  Unconfined), so awaiting the detach alone would race the outcome's
     *  replacement of the progress notice (the red run of the first shape
     *  caught exactly that). */
    private fun awaitOutcomeNotice(service: WipedImportRepairService, expectedTitle: String) {
        val progressTitle =
            service.getString(com.antivocale.app.R.string.wiped_imports_progress_title)
        kotlinx.coroutines.test.runTest {
            await("the outcome to replace the progress notice") {
                val posted = Shadows.shadowOf(
                    service.getSystemService(NotificationManager::class.java)).allNotifications
                posted.isNotEmpty() && posted.single()
                    .extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() != progressTitle
            }
        }
        val shadow = Shadows.shadowOf(service)
        assertFalse(
            "a foreground stop ran before the assertions (the flag the shadow clears on every stop mode)",
            shadow.isLastForegroundNotificationAttached)
        assertFalse(
            "the outcome arms must not ride REMOVE (the quiet zero and timeout arms do)",
            shadow.notificationShouldRemoved)
        val notifications = Shadows.shadowOf(
            service.getSystemService(NotificationManager::class.java)).allNotifications
        assertEquals("exactly the outcome notice is on the shade", 1, notifications.size)
        assertEquals(
            expectedTitle,
            notifications.single().extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    @Test
    fun `a zero-count repair stops foreground with REMOVE and posts nothing`() {
        // TASK-1380 round 2: the stop-MODE pin the round-1 fix lacked. On
        // device the app-issued cancel after DETACH lost the platform race
        // (the notice is the system's record; research note on the task),
        // so the quiet zero must ride STOP_FOREGROUND_REMOVE: the system
        // cancels the notice inside its own stop transaction.
        val service = Robolectric.buildService(WipedImportRepairService::class.java).create().get()
        val repairer = io.mockk.mockk<com.antivocale.app.data.ExternalImportRepairer>(relaxed = true)
        io.mockk.coEvery { repairer.repairAll() } returns
            com.antivocale.app.data.ExternalImportRepairer.RepairResult(
                attempted = 0, repairedIds = emptyList())
        install(service, repairer)

        service.onStartCommand(
            Intent(service, WipedImportRepairService::class.java), 0, 1)

        kotlinx.coroutines.test.runTest {
            // Poll on the shade's emptiness, not the stop flag: the shadow
            // sets foregroundStopped before it cancels the id, so the flag
            // alone can release the wait one instruction early (code
            // review F4).
            await("the zero-count repair to clear the shade") {
                Shadows.shadowOf(
                    service.getSystemService(NotificationManager::class.java))
                    .allNotifications.isEmpty()
            }
        }
        assertRemovedStopShape(service, "zero arm")
    }

    @Test
    fun `a repair with a recovered outcome detaches the notice and posts the outcome`() {
        val service = Robolectric.buildService(WipedImportRepairService::class.java).create().get()
        val repairer = io.mockk.mockk<com.antivocale.app.data.ExternalImportRepairer>(relaxed = true)
        io.mockk.coEvery { repairer.repairAll() } returns
            com.antivocale.app.data.ExternalImportRepairer.RepairResult(
                attempted = 1, repairedIds = listOf("a"))
        install(service, repairer)

        service.onStartCommand(
            Intent(service, WipedImportRepairService::class.java), 0, 1)

        awaitOutcomeNotice(
            service, service.getString(com.antivocale.app.R.string.wiped_imports_recovered_title))
    }

    @Test
    fun `a throwing repair detaches and posts the honest failure outcome`() {
        // The exception arm coerces attempted to 1 (result null), landing
        // on the failure outcome; its stop must stay DETACH, not catch the
        // zero arm's REMOVE by accident.
        val service = Robolectric.buildService(WipedImportRepairService::class.java).create().get()
        val repairer = io.mockk.mockk<com.antivocale.app.data.ExternalImportRepairer>(relaxed = true)
        io.mockk.coEvery { repairer.repairAll() } throws RuntimeException("simulated repair crash")
        install(service, repairer)

        service.onStartCommand(
            Intent(service, WipedImportRepairService::class.java), 0, 1)

        awaitOutcomeNotice(
            service, service.getString(com.antivocale.app.R.string.wiped_imports_failed_title))
    }

    /** The timeout precondition: a service whose repair sits at a
     *  suspension point, with the flag that proves a later cancellation
     *  actually reached that point (the P2 shape: the CancellationException
     *  must skip the completion tail, so no DETACH + postOutcome can follow
     *  the stop). */
    private class SuspendedRepair(
        val service: WipedImportRepairService,
        val cancellationReached: java.util.concurrent.atomic.AtomicBoolean,
    )

    /** Starts a normal delivery whose repair suspends forever (the 6h
     *  mid-download shape a real timeout interrupts) and returns once the
     *  coroutine is parked, with the progress notice on the shade. */
    private fun startSuspendedRepair(): SuspendedRepair {
        val service = Robolectric.buildService(WipedImportRepairService::class.java).create().get()
        val repairer = io.mockk.mockk<com.antivocale.app.data.ExternalImportRepairer>(relaxed = true)
        val repairStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        val cancellationReached = java.util.concurrent.atomic.AtomicBoolean(false)
        io.mockk.coEvery { repairer.repairAll() } coAnswers {
            repairStarted.set(true)
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                cancellationReached.set(true)
            }
        }
        install(service, repairer)

        service.onStartCommand(
            Intent(service, WipedImportRepairService::class.java), 0, 1)

        kotlinx.coroutines.test.runTest {
            await("the repair to reach its suspension point") { repairStarted.get() }
        }
        assertEquals(
            "precondition: the progress notice is on the shade when the timeout fires",
            1,
            Shadows.shadowOf(service.getSystemService(NotificationManager::class.java))
                .allNotifications.size)
        return SuspendedRepair(service, cancellationReached)
    }

    /** The REMOVE-stop shape both quiet arms pin (TASK-1380's zero arm,
     *  TASK-1386's timeout arm): the mode discriminator and the empty
     *  shade, so the platform why lives in one place. */
    private fun assertRemovedStopShape(service: WipedImportRepairService, arm: String) {
        assertTrue(
            "the $arm must ride STOP_FOREGROUND_REMOVE (the system cancels the notice inside its own stop transaction; an app cancel right after DETACH is dropped by the platform)",
            Shadows.shadowOf(service).notificationShouldRemoved)
        assertTrue(
            "no progress notice and no outcome may survive the $arm",
            Shadows.shadowOf(service.getSystemService(NotificationManager::class.java))
                .allNotifications.isEmpty())
    }

    /** The TASK-1386 pin: the timeout stop itself carries the removal, and
     *  nothing the cancelled job could have posted ever lands. */
    private fun assertTimeoutRemovedStop(repair: SuspendedRepair) {
        kotlinx.coroutines.test.runTest {
            await("the cancellation to reach the suspended repair") {
                repair.cancellationReached.get()
            }
        }
        assertTrue("the timeout arm must stop the service",
            Shadows.shadowOf(repair.service).isStoppedBySelf)
        assertRemovedStopShape(repair.service, "timeout arm")
    }

    @Test
    fun `a dataSync timeout stops foreground with REMOVE and posts nothing`() {
        // TASK-1386: the onTimeout orphan, the same class the TASK-1380
        // zero arm closed for the completing tail. The 6h cap must end in
        // the designed stop with the notice gone, and no outcome may follow
        // it (a cold start re-offers the wipe; the decision is on the task).
        val repair = startSuspendedRepair()

        repair.service.onTimeout(1)

        assertTimeoutRemovedStop(repair)
    }

    @Test
    fun `the Android 15 two-argument timeout override rides the same REMOVE stop`() {
        // The system delivers the dataSync cap to the TWO-argument form on
        // Android 15+; its delegation must land on the same designed stop,
        // or the budget exhaustion ends in the orphan (or the crash the
        // override exists to avoid).
        val repair = startSuspendedRepair()

        repair.service.onTimeout(
            1, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        assertTimeoutRemovedStop(repair)
    }
}
