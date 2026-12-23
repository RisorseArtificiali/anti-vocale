package com.antivocale.app.service

import android.app.Notification
import android.app.Service
import android.content.Intent
import com.antivocale.app.data.PerAppPreferencesManager
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.receiver.TaskerRequestReceiver
import com.antivocale.app.transcription.TranscriptionOrchestrator
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * TASK-1227: deterministic pin of the drain-tail stop-id race
 * (mechanism A) on the interleaving itself. The window under test is the
 * gap between the drain's idle check (batchIdle() true: its batch is done)
 * and its stopSelf: onStartCommand writes lastStartId as its FIRST
 * statement, BEFORE its promotion and before anything is enqueued, so a
 * delivery whose onStartCommand runs inside that window leaves the idle
 * check TRUE while the field already holds the newer id. A stop that
 * reads the field live at stop time then carries the NEWER id; the
 * system's compare-and-stop matches it and tears the service down while
 * that delivery's fgRequired expectation is still armed (the
 * ForegroundServiceDidNotStartInTimeException teardown shape). The fix
 * under pin: the drain captures its stop id BEFORE its idleness decision
 * (the retireIfIdle entry-capture shape), so a delivery landing after
 * the capture degrades the stop to a stale one the system ignores.
 *
 * Mechanics (the InferenceServiceTeardownRaceTest discipline): the drain
 * runs on Dispatchers.IO for real, the test drives onStartCommand on its
 * own thread, and the one suspension-free window is entered by parking
 * the drain's stopForeground call - the last call before the stopSelf
 * in BOTH the pre-fix and post-fix shapes - through a
 * custom Service shadow. startForeground and stopSelf are final on
 * android.app.Service, so no subclass can intercept them; the custom
 * shadow replaces ShadowService for THIS class only (the @Config is
 * class-scoped, the rest of the suite keeps the stock shadow) and
 * records exactly the three lifecycle calls this race needs.
 *
 * What is deliberately NOT modeled: Robolectric does not run
 * ActiveServices' compare-and-stop, so "the newer delivery's service
 * survives" is pinned as "the drain's stop carried the id captured
 * BEFORE the window" - which the stopSelf(int) contract (ignored unless
 * the id is the most recent delivery's) makes a system-side no-op. The
 * second delivery's own drain then owns its teardown and stops with ITS
 * id, which also proves no stranding: the service still stops, only
 * through the delivery that owns it.
 *
 * Determinism: no sleeps, no polling. The park is a CountDownLatch gate,
 * every bounded await is a failure path, and the interleaving order is
 * pinned by the ordered event record.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], shadows = [DrainStopWindowShadow::class])
class InferenceServiceDrainStopIdRaceTest {

    private companion object {
        const val RESULT_TEXT = "una trascrizione velocissima"
        const val TIMEOUT_MS = 10_000L
    }

    @Test
    fun `a delivery inside the drain stop window survives the stop id`() {
        DrainStopWindowShadow.reset()
        val windowEntered = CountDownLatch(1)
        val windowRelease = CountDownLatch(1)
        DrainStopWindowShadow.arm(windowEntered, windowRelease)

        val controller = Robolectric.buildService(InferenceService::class.java)
        val service = controller.create().get()

        // The preference mocks from the teardown-race suite: auto-copy off
        // (no freeze: request 1's result-notification job completes on its
        // own so the drain reaches its park without help), freeze
        // protection off (no keepalive stint on the path), and the strict
        // reads the result-notification and auto-save arms consult.
        val preferences = mockk<PreferencesManager>()
        every { preferences.autoCopyEnabled } returns flowOf(false)
        every { preferences.freezeProtectionEnabled } returns flowOf(false)
        every { preferences.outputFolderUri } returns flowOf(null)
        every { preferences.transcriptExportFormat } returns flowOf("TXT")
        every { preferences.autoSaveSourceNames } returns flowOf(false)
        every { preferences.readingMode } returns flowOf("SHEET")

        // The orchestrator answers from inside processRequest exactly as
        // production does. Delivery 1 completes instantly (its drain must
        // run to the park); delivery 2 parks inside processRequest on a
        // test gate so ITS drain cannot reach its own stop before the
        // assertions read the first stop id.
        val orchestrator = mockk<TranscriptionOrchestrator>(relaxed = true)
        val callIndex = AtomicInteger(0)
        val secondDeliveryGate = CompletableDeferred<Unit>()
        coEvery {
            orchestrator.processRequest(
                any(), any(), any(),
                // TASK-1089: the override block rides one RequestOverrides.
                any(), any(), any(), any(), any(), any(), any(),
            )
        } coAnswers {
            val listener = args.filterIsInstance<TranscriptionListener>().first()
            if (callIndex.incrementAndGet() > 1) secondDeliveryGate.await()
            listener.onSuccess(
                taskId = args[0] as String, // first parameter of processRequest
                resultText = RESULT_TEXT,
                isShareRequest = true,
                sourcePackage = null, // per-app prefs path never engages: fewer mocks
                durationMs = 1234L,
            )
            Result.success(RESULT_TEXT)
        }

        inject(service, "preferencesManager", preferences)
        inject(service, "perAppPreferencesManager", mockk<PerAppPreferencesManager>(relaxed = true))
        inject(service, "orchestrator", orchestrator)
        inject(service, "logDao", mockk<LogDao>(relaxed = true))

        // Delivery 1 (startId 1): a fast single-chunk request whose drain
        // will park inside its stop window. The job handle is captured
        // before anything can overwrite it: delivery 2's own processQueue
        // reassigns currentProcessingJob while this drain is parked.
        service.onStartCommand(request("drain-stop-1"), 0, 1)
        val drain1 = drainJobOf(service)
        assertTrue(
            "the drain never reached its stop window (the idle check never passed)",
            windowEntered.await(TIMEOUT_MS, TimeUnit.MILLISECONDS),
        )

        // THE INTERLEAVING (mechanism A): delivery 2's onStartCommand runs
        // while drain 1 is parked between its idle check and its stopSelf.
        // It writes the field (its first statement), promotes, and enqueues
        // before returning; its processQueue launches drain 2, which parks
        // inside processRequest on the test gate above.
        service.onStartCommand(request("drain-stop-2"), 0, 2)
        assertTrue(
            "delivery 2 must promote while the drain is parked in its stop window",
            DrainStopWindowShadow.events.indexOf(DrainStopWindowShadow.STOP_FOREGROUND) <
                DrainStopWindowShadow.events.lastIndexOf(DrainStopWindowShadow.START_FOREGROUND),
        )

        // Release the park: the drain finishes its stop with whichever id
        // its shape reads - the live field pre-fix, the tail-entry capture
        // post-fix.
        DrainStopWindowShadow.disarm()
        windowRelease.countDown()
        runBlocking { withTimeout(TIMEOUT_MS) { drain1.join() } }

        // The pinned claim: the drain's stop carries the id captured BEFORE
        // the window (delivery 1's), never the live field's newer value.
        // Pre-fix this fails with a recorded 2; post-fix it passes with 1.
        assertEquals(
            "the drain's stop must use the pre-window captured id, not the newer delivery's",
            1,
            DrainStopWindowShadow.stopSelfIds.first(),
        )

        // The newer delivery's own drain owns its teardown: release its
        // processing gate, let it serve the request, and its stop carries
        // ITS id - the service still ends up stopped, only through the
        // delivery that owns it (no stranding, no stop with a foreign id).
        secondDeliveryGate.complete(Unit)
        val drain2 = drainJobOf(service)
        runBlocking { withTimeout(TIMEOUT_MS) { drain2.join() } }
        assertEquals(
            "the second delivery's own drain must stop with its own id, after the stale first stop",
            listOf(1, 2),
            DrainStopWindowShadow.stopSelfIds.toList(),
        )
    }

    // ---- helpers ----

    /** The share-shaped audio request the Tasker-style intent carries. */
    private fun request(taskId: String): Intent = Intent().apply {
        putExtra(TaskerRequestReceiver.EXTRA_TASK_ID, taskId)
        putExtra(TaskerRequestReceiver.EXTRA_REQUEST_TYPE, "audio")
        putExtra(TaskerRequestReceiver.EXTRA_PROMPT, "")
        putExtra(TaskerRequestReceiver.EXTRA_FILE_PATH, "/nonexistent/$taskId.wav")
        putExtra(InferenceService.EXTRA_SOURCE, "share")
    }

    /** Posts the given [value] into one of the service's @Inject lateinit fields. */
    private fun inject(service: InferenceService, name: String, value: Any?) {
        val field = InferenceService::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(service, value)
    }

    /**
     * The drain coroutine created by processQueue(). Delivery 2's
     * processQueue reassigns it while drain 1 is parked, so the handle for
     * each drain must be captured at its own onStartCommand.
     */
    private fun drainJobOf(service: InferenceService): Job {
        val field = InferenceService::class.java.getDeclaredField("currentProcessingJob")
        field.isAccessible = true
        return field.get(service) as Job
    }
}

/**
 * Robolectric shadow for THIS test class only: parks the caller inside
 * Service.stopForeground(int) - the call immediately preceding the
 * drain's stopSelf in both fix shapes - and records the
 * promotion/stop lifecycle in an ordered event list. Replaces the stock
 * ShadowService for the class-scoped @Config; the three methods below are
 * the only Service shadow behavior this test's flow touches (the stock
 * shadow's notification bookkeeping is not consulted by any assertion
 * here).
 */
@Implements(Service::class)
class DrainStopWindowShadow {

    @Implementation
    fun startForeground(id: Int, notification: Notification?) {
        record(START_FOREGROUND)
    }

    @Implementation
    fun stopForeground(flags: Int) {
        record(STOP_FOREGROUND)
        windowEntered?.countDown()
        // The park: hold the caller between its idle check and its
        // stopSelf. Bounded: a test that never releases fails on its own
        // timeout instead of hanging.
        windowRelease?.await(PARK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    @Implementation
    fun stopSelf(startId: Int) {
        record(STOP_SELF)
        stopSelfIds.add(startId)
    }

    companion object {
        const val START_FOREGROUND = "startForeground"
        const val STOP_FOREGROUND = "stopForeground"
        const val STOP_SELF = "stopSelf"
        private const val PARK_TIMEOUT_SECONDS = 10L

        val events = CopyOnWriteArrayList<String>()
        val stopSelfIds = CopyOnWriteArrayList<Int>()

        @Volatile private var windowEntered: CountDownLatch? = null
        @Volatile private var windowRelease: CountDownLatch? = null

        fun arm(entered: CountDownLatch, release: CountDownLatch) {
            windowEntered = entered
            windowRelease = release
        }

        /** Clears the park so later drains (delivery 2's) pass straight through. */
        fun disarm() {
            windowEntered = null
            windowRelease = null
        }

        fun reset() {
            events.clear()
            stopSelfIds.clear()
            disarm()
        }

        private fun record(event: String) {
            events.add(event)
        }
    }
}
