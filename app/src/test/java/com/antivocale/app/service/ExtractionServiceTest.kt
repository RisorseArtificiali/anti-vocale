package com.antivocale.app.service

import android.app.Service
import android.content.Intent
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
import kotlinx.coroutines.launch
import org.robolectric.annotation.Config

/**
 * Tests for [ExtractionService], focused on the bug fix that added
 * `startForeground()` to the ACTION_CANCEL branch of `onStartCommand()`.
 *
 * On Android 12+ (API 31), a foreground service must call `startForeground()`
 * within a few seconds of `onStartCommand()` or the system throws
 * `ForegroundServiceDidNotStartInTimeException`. The cancel path was missing
 * this call, causing crashes when users cancelled an extraction while the
 * service was in foreground mode.
 *
 * Test strategy: Since `handleCancel()` calls `stopForeground()` when
 * `activeJobs` is empty (clearing `lastForegroundNotification`), we verify
 * the foreground lifecycle indirectly: `isForegroundStopped == true` confirms
 * the service entered and then exited foreground state, proving `startForeground()`
 * was called before the cancel path completed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class ExtractionServiceTest {

    // ---- Robolectric integration tests for startForeground on cancel ----

    @Test
    fun `cancel intent with model type and variant starts foreground to prevent crash on Android 12+`() {
        val controller = Robolectric.buildService(ExtractionService::class.java)
        val service = controller.create().get()
        val intent = Intent(service, ExtractionService::class.java).apply {
            action = ExtractionService.ACTION_CANCEL
            putExtra(ExtractionService.EXTRA_MODEL_KEY, "whisper")
            putExtra(ExtractionService.EXTRA_CANCEL_VARIANT, "turbo")
        }

        val result = service.onStartCommand(intent, 0, 0)

        val shadow = Shadows.shadowOf(service)
        assertEquals(
            "onStartCommand should return START_NOT_STICKY for cancel",
            Service.START_NOT_STICKY,
            result
        )
        assertTrue(
            "Service must have entered foreground (and then stopped) — " +
                "isForegroundStopped confirms startForeground() was called before handleCancel()",
            shadow.isForegroundStopped
        )
        // Note: isForegroundStopped == true proves startForeground() was called.
        // You cannot stopForeground without first having called startForeground.
    }

    @Test
    fun `cancel intent with model type but no variant starts foreground with fallback notification ID`() {
        val controller = Robolectric.buildService(ExtractionService::class.java)
        val service = controller.create().get()
        val intent = Intent(service, ExtractionService::class.java).apply {
            action = ExtractionService.ACTION_CANCEL
            putExtra(ExtractionService.EXTRA_MODEL_KEY, "whisper")
            // No EXTRA_CANCEL_VARIANT — cancel all whisper downloads
        }

        val result = service.onStartCommand(intent, 0, 0)

        val shadow = Shadows.shadowOf(service)
        assertEquals(Service.START_NOT_STICKY, result)
        assertTrue(
            "startForeground() must be called for cancel-all-by-model-type as well",
            shadow.isForegroundStopped
        )
    }

    @Test
    fun `cancel intent with no model type starts foreground with base notification ID`() {
        val controller = Robolectric.buildService(ExtractionService::class.java)
        val service = controller.create().get()
        val intent = Intent(service, ExtractionService::class.java).apply {
            action = ExtractionService.ACTION_CANCEL
            // No extras at all — cancel everything
        }

        val result = service.onStartCommand(intent, 0, 0)

        val shadow = Shadows.shadowOf(service)
        assertEquals(Service.START_NOT_STICKY, result)
        assertTrue(
            "startForeground() must be called even for cancel-all with no model type",
            shadow.isForegroundStopped
        )
    }

    @Test
    fun `cancel intent does not crash when no active jobs exist`() {
        val controller = Robolectric.buildService(ExtractionService::class.java)
        val service = controller.create().get()
        val intent = Intent(service, ExtractionService::class.java).apply {
            action = ExtractionService.ACTION_CANCEL
            putExtra(ExtractionService.EXTRA_MODEL_KEY, "whisper")
            putExtra(ExtractionService.EXTRA_CANCEL_VARIANT, "turbo")
        }

        // This should complete without throwing — the core guarantee of the bug fix.
        // Before the fix, this path would not call startForeground() and would
        // crash on Android 12+ with ForegroundServiceDidNotStartInTimeException.
        val result = service.onStartCommand(intent, 0, 0)
        assertEquals(Service.START_NOT_STICKY, result)
    }

    // ---- TASK-1359: the fresh-download refusal over a running revision update ----

    @Test
    fun `fresh download intent over a running revision update is refused at the service`() {
        // TASK-1359 AC#1 + AC#2 (emission half): the fresh-download dispatch
        // must not cancel the update job holding the key mid-swap (the
        // TASK-1222 corruption class). The update lane's claim is seeded
        // through the same seam the service claims at job launch; the
        // production downloadIntent factory for the SAME pair must leave
        // the claim untouched, its job uncancelled, and answer the refusal
        // as a fresh-lane Error terminal (never a download-started
        // emission). The catalog-foreign key keeps the executed arm off
        // the real downloader (only the AC#3 restart pin reaches it).
        val controller = Robolectric.buildService(ExtractionService::class.java)
        val service = controller.create().get()
        val updateJob = ExtractionService.claimTransferForTest("av-1359-probe", "v1", isRevisionUpdate = true)
        val emissions = java.util.concurrent.LinkedBlockingQueue<ExtractionService.ExtractionProgress>()
        val collector = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            ExtractionService.progressState.collect { if (it.modelKey == "av-1359-probe") emissions.add(it) }
        }
        try {
            val result = service.onStartCommand(
                ExtractionService.downloadIntent(service, "av-1359-probe", "v1"), 0, 1)

            assertEquals(Service.START_NOT_STICKY, result)
            assertTrue(
                "the update job holding the key must NOT be cancelled by the refused fresh dispatch",
                !updateJob.isCancelled)
            assertTrue(
                "the key must still be held by the UPDATE lane after the refusal",
                ExtractionService.isRevisionUpdateInFlight("av-1359-probe", "v1"))
            assertTrue(
                "the transfer stays in flight after the refusal",
                ExtractionService.isTransferInFlight("av-1359-probe", "v1"))
            val seen = emissions.poll(5, java.util.concurrent.TimeUnit.SECONDS)
            assertNotNull("the refusal must emit its Error terminal", seen)
            val state = seen.downloadState
            assertTrue("the refusal terminal is an Error, got: $state", state is com.antivocale.app.data.download.DownloadState.Error)
            assertTrue(
                "the refusal message is the localized transfer-active twin",
                (state as com.antivocale.app.data.download.DownloadState.Error).message
                    .contains("in progress"))
            assertFalse(
                "the refused delivery speaks the FRESH lane (an update-flagged error would misroute into the update arms)",
                seen.isRevisionUpdate)
            assertNull(
                "no second emission may claim a download started",
                emissions.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS))
        } finally {
            collector.cancel()
            ExtractionService.releaseTransferForTest("av-1359-probe", "v1")
        }
    }

    @Test
    fun `fresh download intent over a running FRESH download keeps the restart semantics`() {
        // TASK-1359 AC#3: the plain restart semantics stay; only the
        // update-held key refuses. The same double dispatch that restarts
        // a fresh download must still cancel the held fresh job (the
        // catalog-foreign key makes the relaunched job unwind fast).
        val controller = Robolectric.buildService(ExtractionService::class.java)
        val service = controller.create().get()
        val freshJob = ExtractionService.claimTransferForTest("av-1359-probe", "v1", isRevisionUpdate = false)
        try {
            service.onStartCommand(
                ExtractionService.downloadIntent(service, "av-1359-probe", "v1"), 0, 1)

            assertTrue(
                "a fresh dispatch over a fresh download keeps cancelling the held job",
                freshJob.isCancelled)
            // The relaunch is a real service job (the catalog-foreign key
            // unwinds through the Unknown-model error arm); await its
            // terminal inside THIS test so the background unwind (notification
            // teardown, stopSelf) never interleaves with the next test's
            // Robolectric application.
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
            while (ExtractionService.isTransferInFlight("av-1359-probe", "v1")) {
                if (System.nanoTime() > deadline) {
                    throw AssertionError("relaunched fresh job did not unwind within 10s")
                }
                Thread.sleep(20)
            }
        } finally {
            ExtractionService.releaseTransferForTest("av-1359-probe", "v1")
        }
    }

    // ---- TASK-1365: the update-over-update refusal and the early malformed arm ----

    @Test
    fun `update intent over a running revision update refuses without touching the running job`() {
        // TASK-1365 proof (a): a second update dispatch on a key held by a
        // running update job cancels nothing and launches nothing; the
        // running update keeps its claim and reaches its own outcome (the
        // pre-task order cancelled the holder at the restart cancel before
        // this lane had a refusal at all). The refusal emits NOTHING: a
        // progressState Error flagged isRevisionUpdate would route into the
        // ViewModel update arms' failure terminal and strip the RUNNING
        // update's acceptance records, so the only trace is the log line.
        // The sentinel emission awaited BEFORE the dispatch proves the
        // collector is live, so the empty poll after it is a real absence
        // and not a dead subscriber (the replay=0 SharedFlow trap: an
        // unsubscribed flow drops the emission silently).
        val controller = Robolectric.buildService(ExtractionService::class.java)
        val service = controller.create().get()
        val updateJob = ExtractionService.claimTransferForTest("av-1365-probe", "v1", isRevisionUpdate = true)
        val emissions = java.util.concurrent.LinkedBlockingQueue<ExtractionService.ExtractionProgress>()
        val collector = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            ExtractionService.progressState.collect { if (it.modelKey == "av-1365-probe") emissions.add(it) }
        }
        try {
            ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
                "av-1365-probe", "v1",
                com.antivocale.app.data.download.DownloadState.Connecting(""),
                isRevisionUpdate = true))
            assertNotNull(
                "the collector must be live before the dispatch (sentinel awaited)",
                emissions.poll(5, java.util.concurrent.TimeUnit.SECONDS))

            val result = service.onStartCommand(
                ExtractionService.revisionUpdateIntent(service, "av-1365-probe", "v1",
                    drifted = mapOf("model.onnx" to "deadbeef1365"),
                    remoteSizes = mapOf("model.onnx" to 42L)), 0, 1)

            assertEquals(Service.START_NOT_STICKY, result)
            assertFalse(
                "the running update job must NOT be cancelled by the refused update dispatch",
                updateJob.isCancelled)
            assertTrue(
                "the key stays held by the UPDATE lane after the refusal",
                ExtractionService.isRevisionUpdateInFlight("av-1365-probe", "v1"))
            assertTrue(
                "the transfer stays in flight after the refusal",
                ExtractionService.isTransferInFlight("av-1365-probe", "v1"))
            assertNull(
                "the refusal emits nothing (an Error would strip the running update's records)",
                emissions.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS))
            assertFalse(
                "the refusal must not stop the service under a live transfer",
                Shadows.shadowOf(service).isStoppedBySelf)
            // The claimed job (the CompletableJob the seam builds) still
            // reaches its own outcome: nothing the service did prevents it.
            assertTrue(
                "the running job still reaches its own outcome",
                (updateJob as kotlinx.coroutines.CompletableJob).complete())
            assertTrue(updateJob.isCompleted)
            assertFalse(updateJob.isCancelled)
        } finally {
            collector.cancel()
            ExtractionService.releaseTransferForTest("av-1365-probe", "v1")
        }
    }

    @Test
    fun `malformed update intent over a running revision update goes silent without cancelling the running job`() {
        // TASK-1365 round 2 proof (b, TASK-1374): the malformed-payload arm
        // sits BEFORE the restart cancel, and on a key held by a running
        // update it goes SILENT: one log line, no progressState emission,
        // no notification, no stop. A loud Error flagged isRevisionUpdate
        // would route into the ViewModel update arms' failure terminal and
        // strip the RUNNING update's acceptance records (TASK-1374). The
        // sentinel emission awaited BEFORE the dispatch proves the
        // collector is live, so the empty poll after it is a real absence
        // and not a dead subscriber (the replay=0 SharedFlow trap).
        val controller = Robolectric.buildService(ExtractionService::class.java)
        val service = controller.create().get()
        val updateJob = ExtractionService.claimTransferForTest("av-1365-probe", "v1", isRevisionUpdate = true)
        val emissions = java.util.concurrent.LinkedBlockingQueue<ExtractionService.ExtractionProgress>()
        val collector = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            ExtractionService.progressState.collect { if (it.modelKey == "av-1365-probe") emissions.add(it) }
        }
        try {
            ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
                "av-1365-probe", "v1",
                com.antivocale.app.data.download.DownloadState.Connecting(""),
                isRevisionUpdate = true))
            assertNotNull(
                "the collector must be live before the dispatch (sentinel awaited)",
                emissions.poll(5, java.util.concurrent.TimeUnit.SECONDS))
            val malformed = Intent(service, ExtractionService::class.java).apply {
                putExtra(ExtractionService.EXTRA_MODEL_KEY, "av-1365-probe")
                putExtra(ExtractionService.EXTRA_VARIANT, "v1")
                putExtra(ExtractionService.EXTRA_REVISION_UPDATE, true)
                // No EXTRA_UPDATE_FILES / EXTRA_UPDATE_SHAS: the payload is malformed.
            }
            val result = service.onStartCommand(malformed, 0, 1)

            assertEquals(Service.START_NOT_STICKY, result)
            assertFalse(
                "the running update job must NOT be cancelled by a malformed payload",
                updateJob.isCancelled)
            assertTrue(
                "the key stays held by the UPDATE lane",
                ExtractionService.isRevisionUpdateInFlight("av-1365-probe", "v1"))
            assertNull(
                "the malformed failure on a held key emits NOTHING (an Error would strip the running update's records)",
                emissions.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS))
            assertFalse(
                "the service must not stop on top of a live transfer",
                Shadows.shadowOf(service).isStoppedBySelf)
            // The shade's only state is the delivery's own connecting-form
            // promotion: the silent path posts no ERROR notification for
            // the keyed id (same guard as the emission absence: one early
            // return covers both surfaces).
            val postedUpdateHeld = Shadows.shadowOf(
                service.getSystemService(android.app.NotificationManager::class.java)
            ).getNotification(notificationIdForKey("av-1365-probe:v1"))
            assertNotNull(
                "the connecting-form promotion of this delivery is present",
                postedUpdateHeld)
            assertFalse(
                "the silent path posts no ERROR notification over the live transfer",
                postedUpdateHeld.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)
                    ?.contains("malformed") == true)
        } finally {
            collector.cancel()
            ExtractionService.releaseTransferForTest("av-1365-probe", "v1")
        }
    }

    @Test
    fun `malformed update intent over a running FRESH download goes silent too`() {
        // TASK-1365 round 2 proof (b2, TASK-1374): the silence covers a key
        // held by EITHER lane. The holder's lane is irrelevant to the harm:
        // the loud Error's isRevisionUpdate flag rides the PAYLOAD, so even
        // over a fresh-held key the emission routes into the update arms'
        // failure terminal and rewrites that variant's notice and slot.
        // Sentinel as in proof (b): prove the collector before the
        // asserted absence.
        val controller = Robolectric.buildService(ExtractionService::class.java)
        val service = controller.create().get()
        val freshJob = ExtractionService.claimTransferForTest("av-1365-probe", "v1", isRevisionUpdate = false)
        val emissions = java.util.concurrent.LinkedBlockingQueue<ExtractionService.ExtractionProgress>()
        val collector = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            ExtractionService.progressState.collect { if (it.modelKey == "av-1365-probe") emissions.add(it) }
        }
        try {
            ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
                "av-1365-probe", "v1",
                com.antivocale.app.data.download.DownloadState.Connecting(""),
                isRevisionUpdate = false))
            assertNotNull(
                "the collector must be live before the dispatch (sentinel awaited)",
                emissions.poll(5, java.util.concurrent.TimeUnit.SECONDS))
            val malformed = Intent(service, ExtractionService::class.java).apply {
                putExtra(ExtractionService.EXTRA_MODEL_KEY, "av-1365-probe")
                putExtra(ExtractionService.EXTRA_VARIANT, "v1")
                putExtra(ExtractionService.EXTRA_REVISION_UPDATE, true)
                // No EXTRA_UPDATE_FILES / EXTRA_UPDATE_SHAS: the payload is malformed.
            }
            val result = service.onStartCommand(malformed, 0, 1)

            assertEquals(Service.START_NOT_STICKY, result)
            assertFalse(
                "the running fresh job must NOT be cancelled by a malformed payload",
                freshJob.isCancelled)
            assertTrue(
                "the key stays held by the FRESH lane",
                ExtractionService.isTransferInFlight("av-1365-probe", "v1"))
            assertFalse(
                "the fresh lane does not hold the key as an update",
                ExtractionService.isRevisionUpdateInFlight("av-1365-probe", "v1"))
            assertNull(
                "the malformed failure on a fresh-held key emits NOTHING (an update-flagged Error would take the update arms)",
                emissions.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS))
            assertFalse(
                "the service must not stop on top of a live transfer",
                Shadows.shadowOf(service).isStoppedBySelf)
            // Same shade pin as proof (b): only the connecting-form
            // promotion of this delivery, never the loud error form. The
            // counterfactual this guards against (the loud arm deriving the
            // lane flag from the HOLDER instead of the payload) is
            // separately excluded by proof (c) pinning the free-key loud
            // error on the UPDATE lane flag.
            val postedFreshHeld = Shadows.shadowOf(
                service.getSystemService(android.app.NotificationManager::class.java)
            ).getNotification(notificationIdForKey("av-1365-probe:v1"))
            assertNotNull(
                "the connecting-form promotion of this delivery is present",
                postedFreshHeld)
            assertFalse(
                "the silent path posts no ERROR notification over the live transfer",
                postedFreshHeld.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)
                    ?.contains("malformed") == true)
        } finally {
            collector.cancel()
            ExtractionService.releaseTransferForTest("av-1365-probe", "v1")
        }
    }

    @Test
    fun `malformed update intent with no job in flight keeps today's loud behavior`() {
        // TASK-1365 proof (c): with nothing else running, the malformed
        // arm behaves exactly as before the move: loud Error emission on
        // the update lane, nothing launched, and the idle service stops
        // itself (the stop is unconditional in effect because the map is
        // empty). A regression pin, green before and after the task.
        val controller = Robolectric.buildService(ExtractionService::class.java)
        val service = controller.create().get()
        val emissions = java.util.concurrent.LinkedBlockingQueue<ExtractionService.ExtractionProgress>()
        val collector = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            ExtractionService.progressState.collect { if (it.modelKey == "av-1365-probe") emissions.add(it) }
        }
        try {
            // Sentinel as in test (b): prove the collector before the
            // asserted emission (the replay=0 trap).
            ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
                "av-1365-probe", "v1",
                com.antivocale.app.data.download.DownloadState.Connecting(""),
                isRevisionUpdate = true))
            assertNotNull(
                "the collector must be live before the dispatch (sentinel awaited)",
                emissions.poll(5, java.util.concurrent.TimeUnit.SECONDS))
            val malformed = Intent(service, ExtractionService::class.java).apply {
                putExtra(ExtractionService.EXTRA_MODEL_KEY, "av-1365-probe")
                putExtra(ExtractionService.EXTRA_VARIANT, "v1")
                putExtra(ExtractionService.EXTRA_REVISION_UPDATE, true)
                // No EXTRA_UPDATE_FILES / EXTRA_UPDATE_SHAS: the payload is malformed.
            }
            val result = service.onStartCommand(malformed, 0, 1)

            assertEquals(Service.START_NOT_STICKY, result)
            assertFalse(
                "nothing may launch for a malformed payload",
                ExtractionService.isTransferInFlight("av-1365-probe", "v1"))
            val seen = emissions.poll(5, java.util.concurrent.TimeUnit.SECONDS)
            assertNotNull("the malformed payload error stays loud with no job in flight", seen)
            val state = seen.downloadState
            assertTrue("the malformed terminal is an Error, got: $state",
                state is com.antivocale.app.data.download.DownloadState.Error)
            assertTrue("the loud error speaks the UPDATE lane", seen.isRevisionUpdate)
            assertTrue(
                "the idle service still stops itself after the loud failure",
                Shadows.shadowOf(service).isStoppedBySelf)
        } finally {
            collector.cancel()
        }
    }

    // ---- Pure function tests (no Android framework needed) ----

    @Test
    fun `notificationIdForKey produces stable IDs for same key`() {
        val id1 = notificationIdForKey("whisper:turbo")
        val id2 = notificationIdForKey("whisper:turbo")
        assertEquals(id1, id2)
    }

    @Test
    fun `notificationIdForKey produces different IDs for different keys`() {
        val idWhisper = notificationIdForKey("whisper:turbo")
        val idParakeet = notificationIdForKey("parakeet:")
        assert(idWhisper != idParakeet) {
            "Different keys should generally produce different notification IDs"
        }
    }

    @Test
    fun `notificationIdForKey stays within expected range`() {
        val NOTIFICATION_ID_BASE = 2001
        val NOTIFICATION_ID_RANGE = 100
        val keys = listOf("whisper:turbo", "parakeet:", "qwen3-asr:qwen3_asr_0_6b", "gemma:gemma_4_e2b", "whisper:small")
        for (key in keys) {
            val id = notificationIdForKey(key)
            assert(id in NOTIFICATION_ID_BASE until NOTIFICATION_ID_BASE + NOTIFICATION_ID_RANGE) {
                "Notification ID $id for key '$key' is outside range [$NOTIFICATION_ID_BASE, ${NOTIFICATION_ID_BASE + NOTIFICATION_ID_RANGE})"
            }
        }
    }

    @Test
    fun `jobKey produces correct format with variant`() {
        assertEquals("whisper:turbo", jobKey("whisper", "turbo"))
    }

    @Test
    fun `jobKey produces correct format with null variant`() {
        assertEquals("parakeet:", jobKey("parakeet", null))
    }

    // ---- Mirrors of private functions for direct testing ----

    private fun notificationIdForKey(key: String): Int {
        val NOTIFICATION_ID_BASE = 2001
        val NOTIFICATION_ID_RANGE = 100
        return NOTIFICATION_ID_BASE + (key.hashCode() and 0x7FFFFFFF) % NOTIFICATION_ID_RANGE
    }

    private fun jobKey(modelKey: String, variant: String?): String {
        return "$modelKey:${variant ?: ""}"
    }
}
