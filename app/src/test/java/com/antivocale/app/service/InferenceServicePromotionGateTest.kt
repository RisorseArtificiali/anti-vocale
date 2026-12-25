package com.antivocale.app.service

import android.app.NotificationManager
import android.content.Intent
import com.antivocale.app.receiver.TaskerRequestReceiver
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.TranscriptionOrchestrator
import com.antivocale.app.util.AppNotificationChannel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * TASK-1030: the promotion-first invariant, restored on the delivery path.
 *
 * Mechanism C (the 1.17.0 recurrence): TASK-1010's deferred re-arm drain
 * ran `unloadActiveBackend()` on the intake thread BEFORE the delivery
 * promotion, so a REQUIRED delivery could spend its whole fgRequired window
 * in native model teardown. The interleaving itself is the assertion: the
 * drain must observe the promotion already happened.
 *
 * Mechanism A (the TASK-1014 recorded-but-unhandled arm): a promotion that
 * THROWS on an EMPTY instance leaves a REQUIRED delivery unsatisfiable; the
 * system raises the same exception whatever the app does, so the failure arm
 * preserves the request through the enqueue path's fallback notification
 * (whose tap is a user-initiated start) and stops the empty service. On a
 * LIVE batch the delivery is not doomed (AOSP arms the per-delivery timeout
 * only when the service is not already foreground) and 1.17.0's
 * report-and-carry-on stands. Control deliveries carry no request identity
 * and must not become notifications.
 *
 * Determinism: the [InferenceService.foregroundPromotion] seam records and
 * still performs the real promotion, the mocked backend manager records the
 * drain, the preserve/stop arm runs synchronously when nothing is tracked
 * (the fresh-service case), and every assertion is read after
 * onStartCommand returns. No sleeps, no polling (the teardown-race test's
 * rule).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class InferenceServicePromotionGateTest {

    private companion object {
        /** The drain-flag barrier's failure bound, the teardown-race
         *  suite's sanctioned ceiling: a wedged drain fails the test,
         *  never hangs the fork. */
        const val DRAIN_BARRIER_TIMEOUT_MS = 10_000L
    }

    /** The reflection-injection seam the teardown race test established. */
    private fun inject(target: Any, field: String, value: Any?) {
        val f = target.javaClass.getDeclaredField(field)
        f.isAccessible = true
        f.set(target, value)
    }

    /** The queue depth increments synchronously inside onStartCommand
     * (before the async drain touches it), so this is the deterministic
     * enqueue-vs-preserve discriminator; the logQueued coVerify alone can
     * race its Dispatchers.IO launch (fable review). */
    private fun pendingCountOf(service: InferenceService): Int {
        val f = InferenceService::class.java.getDeclaredField("pendingCount")
        f.isAccessible = true
        return (f.get(service) as java.util.concurrent.atomic.AtomicInteger).get()
    }

    /** The fallback notification is the only traffic on the tasker_fallback
     * channel, so the channel identifies it without depending on the
     * sequential band id the slot allocator hands out. */
    private fun fallbackNotifications(service: InferenceService) =
        Shadows.shadowOf(service.getSystemService(NotificationManager::class.java))
            .allNotifications
            .filter { it.channelId == AppNotificationChannel.TASKER_FALLBACK.id }

    /** The process-static drain flags: the companion owns them, so every
     * service instance this JVM builds shares one value. Production has
     * exactly one instance per process; the test JVM runs many. */
    private fun companionDrainFlag(name: String): kotlinx.coroutines.flow.MutableStateFlow<Boolean> {
        val flag = InferenceService::class.java.getDeclaredField(name)
        flag.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return flag.get(null) as kotlinx.coroutines.flow.MutableStateFlow<Boolean>
    }

    /** TASK-1286: every test in this class delivers to a service it assumes
     * is the whole process's only state, but the drain flags are JVM-static
     * and the dispatch-race tests return at their first blocking coVerify
     * while their real processQueue() drain is still mid-flight on
     * Dispatchers.IO (after the entry write, the drain's finally is the
     * only later writer, and it runs at drain completion, clearing both
     * flags). A tail that outlives its test leaves _isTranscribing true,
     * so the NEXT test's retireIfIdle entry guard (or the failed-promotion
     * bail arm's idleness re-check) sees a phantom live batch and skips
     * the stop: the 2026-12-25 ps-suite2 red, a 39ms fast-fail of the
     * pause-retire test after its immediate method-order predecessor
     * leaked exactly that drain. _pipEligibleTranscribing rides the same
     * finally and gets the same reset. Establish the fiction explicitly
     * instead of inheriting whatever the previous test left behind. */
    @Before
    fun resetJvmSharedDrainFlags() {
        companionDrainFlag("_isTranscribing").value = false
        companionDrainFlag("_pipEligibleTranscribing").value = false
    }

    /** TASK-1287: the completion barrier every dispatch-race test ends
     *  with. Those tests' blocking coVerifies all pass at points the drain
     *  itself reaches strictly AFTER its entry write of the transcribing
     *  flag, so this await cannot be satisfied by a not-yet-started drain's
     *  initial false: it returns only once the drain's finally wrote the
     *  JVM-shared flag pair back to false, which is the state the next test
     *  in this shared Robolectric fork must inherit (the TASK-1286 red; its
     *  @Before reset only covers a leak already past the entry write, not
     *  one that reaches the write after the next test has started).
     *
     *  Barrier choice, against the TASK-1252 tail re-kick caveat: joining
     *  the currentProcessingJob handle is the wrong shape because the
     *  drain tail's anti-stranding re-kick reassigns that field, and a
     *  handle read after a re-kick can be the gate-bounced no-op rather
     *  than the drain that holds the flags; the flag await waits on the
     *  shared state itself. The re-kick is UNREACHABLE in this class's
     *  fixtures (each test enqueues exactly one request; the cancel
     *  deliveries are control actions that never enqueue), so the tail's
     *  requestQueue.isNotEmpty() check finds an empty queue and the flag
     *  await's own corner (a transient false between that finally and a
     *  re-kicked drain's entry write) cannot occur either; the flag form
     *  still stays correct if a fixture ever grows a second delivery.
     *
     *  _pipEligibleTranscribing is awaited after the main flag, never
     *  skipped: the same finally clears both in adjacent writes, so the
     *  main flag's collector can resume between them, and only this second
     *  await covers that gap (the flag's only other writer, the per-request
     *  dispatch write, sits inside the flag-true stretch, so nothing can
     *  set it true again after the finally).
     *
     *  The await reads the PUBLIC asStateFlow() views, the same instances
     *  the @Before above resets through reflection on the private backing
     *  fields, so the two paths observe one state.
     *
     *  withTimeout is the sanctioned non-poll barrier shape (the
     *  teardown-race suite's `production join closes the same window`
     *  test), ceiling DRAIN_BARRIER_TIMEOUT_MS matching that suite's
     *  TIMEOUT_MS: failure-path only, no sleeps, no retries. */
    private fun awaitDrainFlagClear() {
        runBlocking {
            withTimeout(DRAIN_BARRIER_TIMEOUT_MS) {
                InferenceService.isTranscribing.first { !it }
                InferenceService.pipEligibleTranscribing.first { !it }
            }
        }
    }

    @Test
    fun `a pending re-arm drains only after the delivery promotion (mechanism C)`() {
        val service = Robolectric.buildService(InferenceService::class.java).create().get()
        // Main thread only (the delivery and the drain both run on it), so a
        // plain list records the interleaving.
        val order = mutableListOf<String>()
        service.foregroundPromotion = { notification ->
            order += "promote"
            service.startForeground(InferenceService.NOTIFICATION_ID, notification)
        }
        val backendManager = mockk<TranscriptionBackendManager>(relaxed = true)
        every { backendManager.unloadActiveBackend() } answers { order += "unload" }
        inject(service, "backendManager", backendManager)

        InferenceService.requestRearm()
        // A control delivery is enough to reach the drain, and it keeps the
        // queue empty so no other machinery runs: only the interleaving
        // under test executes.
        service.onStartCommand(
            Intent(service, InferenceService::class.java).setAction(InferenceService.ACTION_CANCEL),
            0, 1)

        assertTrue("the deferred re-arm must still drain at intake", "unload" in order)
        assertEquals(
            "the promotion must precede the re-arm drain (the 1.17.0 crash recurrence)",
            listOf("promote", "unload"),
            order,
        )
    }

    @Test
    fun `a failed promotion preserves a request delivery and queues nothing (mechanism A)`() {
        val service = Robolectric.buildService(InferenceService::class.java).create().get()
        service.foregroundPromotion = { throw SecurityException("simulated FGS restriction") }
        val orchestrator = mockk<TranscriptionOrchestrator>(relaxed = true)
        inject(service, "orchestrator", orchestrator)

        val intent = Intent(service, InferenceService::class.java).apply {
            putExtra(TaskerRequestReceiver.EXTRA_TASK_ID, "gate-1")
            putExtra(TaskerRequestReceiver.EXTRA_REQUEST_TYPE, "audio")
            putExtra(TaskerRequestReceiver.EXTRA_FILE_PATH, "/nonexistent/gate.wav")
        }
        service.onStartCommand(intent, 0, 1)

        assertTrue(
            "the failed delivery must be preserved via the fallback notification",
            fallbackNotifications(service).isNotEmpty(),
        )
        assertEquals("nothing may be queued on the doomed instance", 0, pendingCountOf(service))
        // A queued request would have logged its History row at enqueue
        // time; the IO-launched logQueued can lag the assertion, so this is
        // corroborating rather than load-bearing evidence.
        coVerify(exactly = 0) { orchestrator.logQueued(any(), any(), any(), any(), any(), any(), any()) }
        assertTrue("the empty service must stop itself", Shadows.shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `a failed promotion does not preserve control deliveries (guard)`() {
        val service = Robolectric.buildService(InferenceService::class.java).create().get()
        service.foregroundPromotion = { throw SecurityException("simulated FGS restriction") }

        service.onStartCommand(
            Intent(service, InferenceService::class.java).setAction(InferenceService.ACTION_CANCEL),
            0, 1)

        assertFalse(
            "a control delivery must not become a fallback notification",
            fallbackNotifications(service).isNotEmpty(),
        )
        assertTrue("the empty service must stop itself", Shadows.shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `a failed promotion on a live batch carries on like 1_17_0 (fable review)`() {
        val service = Robolectric.buildService(InferenceService::class.java).create().get()
        service.foregroundPromotion = { throw SecurityException("simulated FGS restriction") }
        // A batch mid-inference: batchIdle() false via the companion
        // transcribing flag (the drain sets it before touching audio), the
        // same field the public isTranscribing flow exposes. The drain gate
        // is pre-armed so the enqueue's processQueue launch stays out: a
        // REAL drain here would outlive the test and leave the JVM-shared
        // transcribing flag set for whichever test runs next.
        companionDrainFlag("_isTranscribing").value = true
        val gate = InferenceService::class.java.getDeclaredField("drainEntered")
        gate.isAccessible = true
        (gate.get(service) as java.util.concurrent.atomic.AtomicBoolean).set(true)
        try {
            val intent = Intent(service, InferenceService::class.java).apply {
                putExtra(TaskerRequestReceiver.EXTRA_TASK_ID, "gate-live")
                putExtra(TaskerRequestReceiver.EXTRA_REQUEST_TYPE, "audio")
                putExtra(TaskerRequestReceiver.EXTRA_FILE_PATH, "/nonexistent/live.wav")
            }
            service.onStartCommand(intent, 0, 1)

            // AOSP arms the per-delivery fgRequired timeout only when the
            // service is not already foreground: a live batch means an
            // earlier promotion answered it, so the delivery is not doomed
            // and must be enqueued, not diverted to a tap-to-run
            // notification (which would also drop any concurrent cancel or
            // nav tap).
            assertEquals("the delivery must be enqueued, not preserved", 1, pendingCountOf(service))
            assertTrue(
                "a live batch must not be diverted to a fallback notification",
                fallbackNotifications(service).isEmpty(),
            )
            assertFalse(
                "a live batch must not be stopped from the failed-promotion arm",
                Shadows.shadowOf(service).isStoppedBySelf,
            )
        } finally {
            companionDrainFlag("_isTranscribing").value = false
        }
    }

    // ---- TASK-1037 phase 4: the ACTION_PAUSE_TASK control delivery ----

    @Test
    fun `a pause delivery with a task id arms only through the orchestrator gate`() {
        val service = Robolectric.buildService(InferenceService::class.java).create().get()
        val orchestrator = mockk<TranscriptionOrchestrator>(relaxed = true)
        every { orchestrator.requestSessionPause("pause-1") } returns true
        inject(service, "orchestrator", orchestrator)

        service.onStartCommand(
            Intent(service, InferenceService::class.java)
                .setAction(InferenceService.ACTION_PAUSE_TASK)
                .putExtra(InferenceService.EXTRA_PAUSE_TASK_ID, "pause-1"),
            0, 1)

        io.mockk.verify(exactly = 1) { orchestrator.requestSessionPause("pause-1") }
        assertTrue(
            "a control delivery must not become a fallback notification",
            fallbackNotifications(service).isEmpty(),
        )
        assertEquals("the pause arms nothing in the queue", 0, pendingCountOf(service))
    }

    @Test
    fun `a pause delivery with no id pauses the tracker's live stint`() {
        val service = Robolectric.buildService(InferenceService::class.java).create().get()
        val orchestrator = mockk<TranscriptionOrchestrator>(relaxed = true)
        every { orchestrator.activeSessionTaskId } returns "live-stint"
        every { orchestrator.requestSessionPause("live-stint") } returns true
        inject(service, "orchestrator", orchestrator)

        // The notification button's shape: action set, no extra.
        service.onStartCommand(
            Intent(service, InferenceService::class.java)
                .setAction(InferenceService.ACTION_PAUSE_TASK),
            0, 1)

        io.mockk.verify(exactly = 1) { orchestrator.requestSessionPause("live-stint") }
    }

    @Test
    fun `the batch cancel settles the in-flight task from the caller's live scope`() {
        val service = Robolectric.buildService(InferenceService::class.java).create().get()
        val orchestrator = mockk<TranscriptionOrchestrator>(relaxed = true)
        inject(service, "orchestrator", orchestrator)
        // An in-flight task exists (the drain's currentTaskId).
        val f = InferenceService::class.java.getDeclaredField("currentTaskId")
        f.isAccessible = true
        f.set(service, "session-task")
        // TASK-1074: the settle is asynchronous now (the tracked launch on
        // the service scope), so the latch is the completion signal, never
        // a pass condition on its own.
        val settled = java.util.concurrent.CountDownLatch(1)
        coEvery { orchestrator.settleUserCancel("session-task", any(), any(), any()) } answers {
            settled.countDown()
        }

        service.onStartCommand(
            Intent(service, InferenceService::class.java).setAction(InferenceService.ACTION_CANCEL),
            0, 1)

        assertTrue(
            "the batch cancel must settle the in-flight task",
            settled.await(10, java.util.concurrent.TimeUnit.SECONDS),
        )
        io.mockk.coVerify(exactly = 1) {
            orchestrator.settleUserCancel("session-task", "Cancelled", 0, any())
        }
    }

    @Test
    fun `a pause delivery for an unknown task is a logged no-op that still retires`() {
        val service = Robolectric.buildService(InferenceService::class.java).create().get()
        val orchestrator = mockk<TranscriptionOrchestrator>(relaxed = true)
        every { orchestrator.requestSessionPause(any()) } returns false
        inject(service, "orchestrator", orchestrator)

        service.onStartCommand(
            Intent(service, InferenceService::class.java)
                .setAction(InferenceService.ACTION_PAUSE_TASK)
                .putExtra(InferenceService.EXTRA_PAUSE_TASK_ID, "stale-id"),
            0, 1)

        io.mockk.verify(exactly = 1) { orchestrator.requestSessionPause("stale-id") }
        assertTrue(
            "an idle pause must not leave the revived service stranded",
            Shadows.shadowOf(service).isStoppedBySelf,
        )
    }

    @Test
    fun `a failed promotion does not preserve a pause delivery (control classification)`() {
        val service = Robolectric.buildService(InferenceService::class.java).create().get()
        service.foregroundPromotion = { throw SecurityException("simulated FGS restriction") }
        val orchestrator = mockk<TranscriptionOrchestrator>(relaxed = true)
        every { orchestrator.activeSessionTaskId } returns "live-stint"
        inject(service, "orchestrator", orchestrator)

        service.onStartCommand(
            Intent(service, InferenceService::class.java)
                .setAction(InferenceService.ACTION_PAUSE_TASK),
            0, 1)

        assertFalse(
            "a pause must not become a fallback notification (it carries no request identity)",
            fallbackNotifications(service).isNotEmpty(),
        )
        assertTrue("the empty service must stop itself", Shadows.shadowOf(service).isStoppedBySelf)
    }

    // ---- TASK-1045: a per-task Cancel racing the dispatch window ----

    /** The shared fixture: a resume request whose hydration gate delivers
     *  arbitrary mid-window traffic (TASK-1045: the cancel under test must
     *  land exactly between the poll and currentTaskId). */
    private fun dispatchRaceFixture(
        midWindowTraffic: (InferenceService) -> Unit,
    ): Pair<InferenceService, TranscriptionOrchestrator> {
        val service = Robolectric.buildService(InferenceService::class.java).create().get()
        val orchestrator = mockk<TranscriptionOrchestrator>(relaxed = true)
        coEvery { orchestrator.prepareSessionResume("race-1", any()) } coAnswers {
            midWindowTraffic(service)
            TranscriptionOrchestrator.SessionResumePlan.Ready(
                filePath = "/data/race.opus", prompt = "", source = "share",
                sourcePackage = null, senderName = null,
                backendOverride = "whisper", languageOverride = null)
        }
        coEvery {
            orchestrator.processRequest(any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any())
        } returns Result.success("ok")
        inject(service, "orchestrator", orchestrator)
        return service to orchestrator
    }

    @Test
    fun `a cancel inside the hydration window drops the run instead of starting it`() {
        val (service, orchestrator) = dispatchRaceFixture { svc ->
            // The cancel arrives exactly mid-hydration: the request is out
            // of the queue and currentTaskId has not taken it yet.
            svc.onStartCommand(
                Intent(svc, InferenceService::class.java)
                    .setAction(InferenceService.ACTION_CANCEL_TASK)
                    .putExtra(InferenceService.EXTRA_CANCEL_TASK_ID, "race-1"),
                0, 2)
        }
        service.onStartCommand(
            com.antivocale.app.service.AudioRequestIntent.resumeSession(service, "race-1"), 0, 1)

        // The cancel's own arm ran (the session close for the unknown id)...
        io.mockk.coVerify(timeout = 2_000) {
            orchestrator.cancelSessionTask("race-1", any())
        }
        // ...and the raced dispatch is DROPPED: the run never starts (the
        // TASK-1045 shape was hours of cancelled work running anyway).
        io.mockk.coVerify(timeout = 2_000, exactly = 0) {
            orchestrator.processRequest(match { it == "race-1" }, any(), any(),
                any(), any(), any(), any(), any(), any(), any())
        }
        awaitDrainFlagClear()
    }

    @Test
    fun `the same window without a cancel dispatches the resume normally`() {
        val (service, orchestrator) = dispatchRaceFixture { }
        service.onStartCommand(
            com.antivocale.app.service.AudioRequestIntent.resumeSession(service, "race-1"), 0, 1)

        io.mockk.coVerify(timeout = 2_000, atLeast = 1) {
            orchestrator.processRequest(match { it == "race-1" }, any(), any(),
                any(), any(), any(), any(), any(), any(), any())
        }
        awaitDrainFlagClear()
    }

    @Test
    fun `a cancel recorded after the dispatch marker check is consumed by the post-assignment re-consume (TASK-1140)`() {
        val (service, orchestrator) = dispatchRaceFixture { }
        hookedCancelMarkerSet(service, "race-1", atRemoveCall = 1)
        service.onStartCommand(
            com.antivocale.app.service.AudioRequestIntent.resumeSession(service, "race-1"), 0, 1)

        // The drop owns the row close (no run to settle). This blocking
        // verify waits for the drain to have processed the dispatch, which
        // is what makes the never-ran assertion below meaningful.
        io.mockk.coVerify(timeout = 2_000, atLeast = 1) {
            orchestrator.abandonRun("race-1", "Cancelled", 0)
        }
        // The run must never start: the bug shape was cancelled work
        // transcribing to completion.
        io.mockk.coVerify(timeout = 2_000, exactly = 0) {
            orchestrator.processRequest(match { it == "race-1" }, any(), any(),
                any(), any(), any(), any(), any(), any(), any())
        }
        // ...and the cancel arm's own session close for the unknown id ran.
        io.mockk.coVerify(timeout = 2_000, atLeast = 1) {
            orchestrator.cancelSessionTask("race-1", any())
        }
        awaitDrainFlagClear()
    }

    @Test
    fun `a cancel recorded after the post-assignment re-consume is caught by the launch-bound gate (TASK-1140)`() {
        val (service, orchestrator) = dispatchRaceFixture { }
        // The interim resolution between the post-assignment re-consume and
        // the run launch suspends, so a cancel whose not-current probe
        // predated the assignment can have its marker add land there, after
        // the re-consume passed. onStartCommand cannot split an arm's probe
        // from its add, so the hook simulates exactly that interleaved add
        // (the arm's session dispatch ran in the fiction; nothing to verify
        // for it here) and answers "nothing recorded yet" so the re-consume
        // misses and the launch-bound gate must catch the marker.
        hookedCancelMarkerSet(service, "race-1", atRemoveCall = 2, simulateStrandedAdd = true)
        service.onStartCommand(
            com.antivocale.app.service.AudioRequestIntent.resumeSession(service, "race-1"), 0, 1)

        io.mockk.coVerify(timeout = 2_000, atLeast = 1) {
            orchestrator.abandonRun("race-1", "Cancelled", 0)
        }
        io.mockk.coVerify(timeout = 2_000, exactly = 0) {
            orchestrator.processRequest(match { it == "race-1" }, any(), any(),
                any(), any(), any(), any(), any(), any(), any())
        }
        awaitDrainFlagClear()
    }

    /** The stranded-add variant: instead of delivering the cancel through
     *  onStartCommand (whose probe would read the id current post-assignment
     *  and take the settle arm), the hook records the marker directly at the
     *  intercepted consumption point, simulating a cancel arm descheduled
     *  between its not-current probe and this add. */
    private fun hookedCancelMarkerSet(service: InferenceService, targetTaskId: String, atRemoveCall: Int, simulateStrandedAdd: Boolean = false) {
        val real = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        var removeCalls = 0
        val hooked = object : MutableSet<String> by real {
            override fun remove(element: String): Boolean {
                if (element == targetTaskId) {
                    removeCalls++
                    if (removeCalls == atRemoveCall) {
                        if (simulateStrandedAdd) {
                            real.add(targetTaskId)
                        } else {
                            service.onStartCommand(
                                AudioRequestIntent.cancelTask(service, targetTaskId), 0, 2)
                        }
                        // The marker just landed; answering with the real
                        // membership would let the drain consume it at this
                        // check. The window under test is a marker recorded
                        // AFTER this check passed, so this call reports
                        // "nothing recorded yet".
                        return false
                    }
                }
                return real.remove(element)
            }
        }
        inject(service, "pendingUserCancels", hooked)
    }
}
