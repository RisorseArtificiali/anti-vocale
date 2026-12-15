package com.antivocale.app.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.service.notification.StatusBarNotification
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.PerAppPreferencesManager
import com.antivocale.app.data.ShareShortcutManager
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.receiver.TaskerRequestReceiver
import com.antivocale.app.transcription.TranscriptionOrchestrator
import io.mockk.coEvery
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1203: the progressive-reading preview, pinned end to end through the
 * REAL InferenceService lifecycle (onCreate + onStartCommand + the drain),
 * with a mocked orchestrator that drives the listener exactly as production
 * does from inside processRequest. Determinism follows the
 * InferenceServiceTeardownRaceTest rules: freezes are CountDownLatch /
 * CompletableDeferred gates, never sleeps, and every bounded await is a
 * failure path, not a pass condition.
 *
 * What each acceptance criterion maps to:
 * - the interim carries the accumulated text and grows per chunk (the
 *   mid-run freeze observes the two-chunk preview on the result channel);
 * - the completion post REPLACES it on the SAME id (one result-channel id
 *   before and after; the final body is the completed result);
 * - single-chunk runs never post an interim (the first post IS the result);
 * - NOTIFICATION mode keeps today's behavior (no interim at all).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class ProgressiveReadingInterimTest {

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val FINAL_TEXT = "primo pezzo secondo pezzo terzo pezzo"
    }

    /** A run frozen after its first interims, released by the test. */
    private class FrozenRun(
        val service: InferenceService,
        val drain: Job,
        val interimsPosted: CountDownLatch,
        val release: CompletableDeferred<Unit>,
    )

    private fun resultChannel(service: InferenceService): List<StatusBarNotification> =
        service.getSystemService(NotificationManager::class.java)
            .activeNotifications
            .filter { it.notification.channelId == InferenceService.RESULT_CHANNEL_ID }

    /**
     * A service with every dependency injected and the given reading mode,
     * driven through one share request whose orchestrator body is [runBody].
     * The shared [FakePreferencesManager] carries every flow the run reads
     * (a strict mock would need one stub per property and throw on the
     * next one the success path learns to read).
     */
    private fun serviceRunning(
        readingMode: String,
        taskId: String = "prog-1",
        runBody: suspend (TranscriptionListener) -> Unit,
    ): Pair<InferenceService, Job> {
        val service = Robolectric.buildService(InferenceService::class.java).create().get()
        val preferences = FakePreferencesManager().apply { _readingMode.value = readingMode }
        val orchestrator = mockk<TranscriptionOrchestrator>(relaxed = true)
        coEvery {
            orchestrator.processRequest(
                any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(),
            )
        } coAnswers {
            runBody(args.filterIsInstance<TranscriptionListener>().first())
            Result.success(FINAL_TEXT)
        }
        inject(service, "preferencesManager", preferences)
        inject(service, "perAppPreferencesManager", mockk<PerAppPreferencesManager>(relaxed = true))
        inject(service, "orchestrator", orchestrator)
        inject(service, "logDao", mockk<LogDao>(relaxed = true))
        inject(service, "shareShortcutManager", mockk<ShareShortcutManager>(relaxed = true))
        service.onStartCommand(shareIntent(taskId), 0, 1)
        return service to drainJobOf(service)
    }

    /**
     * A run frozen after its first two multi-chunk interims, released by
     * the test into a third interim and the terminal callback.
     */
    private fun frozenMultiChunkRun(
        readingMode: String,
        terminal: (TranscriptionListener) -> Unit,
    ): FrozenRun {
        val interimsPosted = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val (service, drain) = serviceRunning(readingMode) { listener ->
            listener.onInterimResult("primo pezzo", "primo pezzo", "", 0, "primo pezzo", 3)
            listener.onInterimResult("secondo pezzo", "secondo pezzo", "", 1, "secondo pezzo", 3)
            interimsPosted.countDown()
            release.await()
            listener.onInterimResult("terzo pezzo", "terzo pezzo", "", 2, "terzo pezzo", 3)
            terminal(listener)
        }
        return FrozenRun(service, drain, interimsPosted, release)
    }

    private fun shareIntent(taskId: String) = Intent().apply {
        putExtra(TaskerRequestReceiver.EXTRA_TASK_ID, taskId)
        putExtra(TaskerRequestReceiver.EXTRA_REQUEST_TYPE, "audio")
        putExtra(TaskerRequestReceiver.EXTRA_PROMPT, "")
        putExtra(TaskerRequestReceiver.EXTRA_FILE_PATH, "/nonexistent/$taskId.wav")
        putExtra(InferenceService.EXTRA_SOURCE, InferenceService.SOURCE_SHARE)
    }

    @Test
    fun `bubble mode grows the preview on one id and the result replaces it in place`() {
        val run = frozenMultiChunkRun("BUBBLE") { listener ->
            listener.onSuccess(
                taskId = "prog-1",
                resultText = FINAL_TEXT,
                isShareRequest = true,
                sourcePackage = null,
                durationMs = 1234L,
            )
        }

        // Mid-run: the two-chunk preview is live on the result channel, on
        // the result allocator's id range, as a bubble conversation.
        assertTrue("the run never reached its interims", run.interimsPosted.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        val mid = resultChannel(run.service)
        assertEquals("exactly one interim slot mid-run", 1, mid.size)
        val interimId = mid.single().id
        val interim = mid.single().notification
        assertTrue(
            "the interim id must come from the result allocator",
            interimId >= ResultNotificationFactory.RESULT_NOTIFICATION_ID_BASE)
        assertNotNull("the interim must be a bubble conversation", interim.bubbleMetadata)
        assertEquals(
            "the preview carries the text accumulated so far",
            "primo pezzo secondo pezzo",
            singleMessage(interim))

        // Completion: the final result re-posts the SAME id with the full text.
        run.release.complete(Unit)
        runBlocking { withTimeout(TIMEOUT_MS) { run.drain.join() } }

        val final = resultChannel(run.service)
        assertEquals("the interim and the result share one slot", listOf(interimId), final.map { it.id })
        assertEquals(
            "the completed result must carry the full transcript",
            FINAL_TEXT,
            singleMessage(final.single().notification))
    }

    @Test
    fun `sheet mode grows the preview as big text and the result replaces it in place`() {
        val run = frozenMultiChunkRun("SHEET") { listener ->
            listener.onSuccess(
                taskId = "prog-1",
                resultText = FINAL_TEXT,
                isShareRequest = true,
                sourcePackage = null,
                durationMs = 1234L,
            )
        }
        assertTrue(run.interimsPosted.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertEquals(
            "primo pezzo secondo pezzo",
            resultChannel(run.service).single().notification
                .extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString())

        run.release.complete(Unit)
        runBlocking { withTimeout(TIMEOUT_MS) { run.drain.join() } }
        val final = resultChannel(run.service)
        assertEquals(1, final.size)
        assertEquals(
            FINAL_TEXT,
            final.single().notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
    }

    @Test
    fun `notification mode keeps today's behavior with no interim`() {
        val run = frozenMultiChunkRun("NOTIFICATION") { listener ->
            listener.onSuccess(
                taskId = "prog-1",
                resultText = FINAL_TEXT,
                isShareRequest = true,
                sourcePackage = null,
                durationMs = 1234L,
            )
        }
        assertTrue(run.interimsPosted.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertTrue(
            "no result-channel notification may exist mid-run in NOTIFICATION mode",
            resultChannel(run.service).isEmpty())

        run.release.complete(Unit)
        runBlocking { withTimeout(TIMEOUT_MS) { run.drain.join() } }
        assertEquals("only the completed result posts", 1, resultChannel(run.service).size)
    }

    @Test
    fun `a single-chunk run posts no interim so the first notification is the result`() {
        val (service, drain) = serviceRunning("BUBBLE", taskId = "prog-single") { listener ->
            // totalChunks 1: the single-chunk arm (streaming partials),
            // which TASK-1203 deliberately leaves out of the preview.
            listener.onInterimResult("tutto", "tutto", "", 0, "tutto", 1)
            listener.onSuccess(
                taskId = "prog-single",
                resultText = "tutto",
                isShareRequest = true,
                sourcePackage = null,
                durationMs = 500L,
            )
        }
        runBlocking { withTimeout(TIMEOUT_MS) { drain.join() } }
        assertEquals(
            "the first and only result-channel post is the result",
            1,
            resultChannel(service).size)
    }

    @Test
    fun `a failed run cancels its half-grown preview instead of leaving it beside the error`() {
        val run = frozenMultiChunkRun("BUBBLE") { listener ->
            listener.onError(
                taskId = "prog-1",
                errorCode = "GENERIC",
                errorMessage = "boom",
                isShareRequest = true,
                isNoModelError = false,
                durationMs = 100L,
            )
        }
        assertTrue(run.interimsPosted.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertEquals("precondition: the interim is live", 1, resultChannel(run.service).size)

        run.release.complete(Unit)
        runBlocking { withTimeout(TIMEOUT_MS) { run.drain.join() } }
        val remaining = resultChannel(run.service)
        assertEquals(
            "only the error notification remains; the preview is gone",
            "boom",
            remaining.single().notification
                .extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
    }

    @Test
    fun `a user cancel mid-run cancels the half-grown preview through the belt`() {
        val run = frozenMultiChunkRun("BUBBLE") { listener ->
            listener.onSuccess(
                taskId = "prog-1",
                resultText = FINAL_TEXT,
                isShareRequest = true,
                sourcePackage = null,
                durationMs = 1234L,
            )
        }
        assertTrue(run.interimsPosted.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertEquals("precondition: the interim is live", 1, resultChannel(run.service).size)

        // The notification's own Cancel arm: the per-task control delivery
        // that cancels the in-flight run. The run is still frozen inside
        // processRequest, so this is exactly the mid-transcription tap.
        // The release is deliberately NEVER completed: a cancelled
        // coroutine's await() unwinds on its own, and completing it here
        // would race the settle's cancellation (a won race lets onSuccess
        // run and post the result).
        run.service.onStartCommand(
            Intent(run.service, InferenceService::class.java).apply {
                action = InferenceService.ACTION_CANCEL_TASK
                putExtra(InferenceService.EXTRA_CANCEL_TASK_ID, "prog-1")
            }, 0, 2)
        runBlocking { withTimeout(TIMEOUT_MS) { run.drain.join() } }
        assertTrue(
            "a cancelled run leaves no preview and posts no result",
            resultChannel(run.service).isEmpty())
    }

    private fun singleMessage(n: Notification): String? =
        androidx.core.app.NotificationCompat.MessagingStyle
            .extractMessagingStyleFromNotification(n)?.messages?.single()?.text?.toString()

    private fun inject(service: InferenceService, name: String, value: Any?) {
        val field = InferenceService::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(service, value)
    }

    private fun drainJobOf(service: InferenceService): Job {
        val field = InferenceService::class.java.getDeclaredField("currentProcessingJob")
        field.isAccessible = true
        return field.get(service) as Job
    }
}
