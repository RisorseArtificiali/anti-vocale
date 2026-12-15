package com.antivocale.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.receiver.TaskerRequestReceiver
import com.antivocale.app.receiver.VoiceNoteIdentityCache
import com.antivocale.app.service.InferenceService
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * TASK-272 (the automatic form): the auto-transcriber's JVM-reachable
 * contract, ported from the deleted offer receiver's test. The
 * service-intent shape (the share path's mirror) and the unresolvable-note
 * early return; the resolved enqueue leg is device territory (the
 * 2026-10-13 trial proved the chain end to end). TASK-821 adds the sender
 * extra; the match-and-race-window policy is pinned in
 * VoiceNoteSenderResolutionTest, next to its siblings.
 */
@RunWith(RobolectricTestRunner::class)
class VoiceNoteAutoTranscriberTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val resolvedUris = mutableListOf<String?>()
    private val resolvedSources = mutableListOf<VoiceNoteSource>()
    private val checkedTaskIds = mutableListOf<String>()

    private fun resolved(p: String) = VoiceNoteTreeGrant.ResolveOutcome.Resolved(p)
    private val unresolved = VoiceNoteTreeGrant.ResolveOutcome.Unresolved
    private val refused = VoiceNoteTreeGrant.ResolveOutcome.Refused

    private fun impl(
        resolveResult: VoiceNoteTreeGrant.ResolveOutcome,
        alreadyTranscribed: Boolean = false,
    ) = VoiceNoteAutoTranscriber(
        context,
        mockk<VoiceNoteTreeGrant> {
            coEvery { resolve(any(), any(), any(), any()) } coAnswers {
                resolvedUris += firstArg<String?>()
                resolvedSources += thirdArg<VoiceNoteSource>()
                resolveResult
            }
        },
        mockk<AudioPreprocessor>(),
        VoiceNoteIdentityCache(),
        mockk<VoiceNoteDuplicateGuard> {
            coEvery { alreadyTranscribed(any()) } coAnswers {
                checkedTaskIds += firstArg<String>()
                alreadyTranscribed
            }
        },
        // TASK-1187: the OFF-path default (every call site below declares
        // incomingOnly = false unless a test says otherwise); relaxed so a
        // stray ledger read answers false.
        mockk<VoiceNoteSkipLedger>(relaxed = true),
    )

    @Test
    fun `enqueue forwards the live tree uri into resolve`() = kotlinx.coroutines.runBlocking {
        // TASK-832 review F1: the middle hop of the three-hop chain. The
        // coordinator pins its own hand-off; this pins enqueue's.
        impl(resolveResult = unresolved)
            .enqueue("/w/PTT-1.opus", 1_000L, treeUri = "content://tree/live", preCopyGate = null, incomingOnly = false)
        assertEquals(listOf<String?>("content://tree/live"), resolvedUris)
    }

    @Test
    fun `serviceIntent mirrors the share path's audio shape`() {
        val serviceIntent = impl(resolved("/local/n.opus"))
            .serviceIntent("/local/n.opus", "/tree/202642/PTT-1.opus", detectedAtMs = 1L)
        assertEquals(
            TaskerRequestReceiver.REQUEST_TYPE_AUDIO,
            serviceIntent.getStringExtra(TaskerRequestReceiver.EXTRA_REQUEST_TYPE))
        assertEquals(
            "the service must receive the RESOLVED sandbox path",
            "/local/n.opus", serviceIntent.getStringExtra(TaskerRequestReceiver.EXTRA_FILE_PATH))
        // The task id derives from the note's unique PTT name (millisecond
        // ids can collide across a burst; review F2).
        assertEquals(
            "voicenote_PTT-1.opus",
            serviceIntent.getStringExtra(TaskerRequestReceiver.EXTRA_TASK_ID))
        assertEquals("com.whatsapp", serviceIntent.getStringExtra(InferenceService.EXTRA_SOURCE_PACKAGE))
        assertEquals(InferenceService.SOURCE_VOICE_NOTE, serviceIntent.getStringExtra(InferenceService.EXTRA_SOURCE))
        assertEquals(InferenceService::class.java.name, serviceIntent.component?.className)
        // TASK-889: the default arm is a LIVE detection; the catch-up flag
        // rides only when the sweep's transcriber passes it (the service
        // suppresses the per-note result notification on it).
        assertEquals(false, serviceIntent.getBooleanExtra(InferenceService.EXTRA_CATCHUP, false))
        val sweepIntent = impl(resolved("/local/n.opus")).serviceIntent(
            "/local/n.opus", "/tree/202642/PTT-1.opus", catchup = true, detectedAtMs = 1L)
        assertEquals(true, sweepIntent.getBooleanExtra(InferenceService.EXTRA_CATCHUP, false))
    }

    @Test
    fun `a Business note is stamped with the Business package and a namespaced task id`() {
        // WhatsApp Business support: History rows and the result
        // notification name the source app from this package, and the
        // namespace keeps the two clients' same-named PTT files apart.
        val serviceIntent = impl(resolved("/local/n.opus")).serviceIntent(
            "/local/n.opus", "/tree/202642/PTT-1.opus", source = VoiceNoteSource.WHATSAPP_BUSINESS,
            detectedAtMs = 1L)
        assertEquals("com.whatsapp.w4b", serviceIntent.getStringExtra(InferenceService.EXTRA_SOURCE_PACKAGE))
        val businessId = serviceIntent.getStringExtra(TaskerRequestReceiver.EXTRA_TASK_ID)
        assertEquals("voicenote_w4b_PTT-1.opus", businessId)
        val whatsAppId = impl(resolved("/local/n.opus")).serviceIntent("/local/n.opus", "/tree/202642/PTT-1.opus", detectedAtMs = 1L)
            .getStringExtra(TaskerRequestReceiver.EXTRA_TASK_ID)
        assertNotEquals("the same PTT name from the two apps must not share an id", whatsAppId, businessId)
        assertEquals(InferenceService.SOURCE_VOICE_NOTE, serviceIntent.getStringExtra(InferenceService.EXTRA_SOURCE))
    }

    /**
     * TASK-966: the watched-folder source carries no originating package
     * (the History row lands ungrouped) and its task id keeps the
     * watched_ namespace, so a same-named file in the watched folder can
     * never collide with either WhatsApp client's row.
     */
    @Test
    fun `a watched-folder note is ungrouped and carries the watched namespace`() {
        // TASK-1055: the id salts on the ARRIVAL bucket (detectedAtMs /
        // 2s, base-36): same arrival -> same id (the 842 guard absorbs a
        // double event), a re-copied file -> a new id (GH #191).
        val serviceIntent = impl(resolved("/local/n.m4a")).serviceIntent(
            "/local/n.m4a", "/storage/emulated/0/Music/Signal/note.m4a",
            source = VoiceNoteSource.WATCHED_FOLDER,
            detectedAtMs = 3_000L)
        assertNull(serviceIntent.getStringExtra(InferenceService.EXTRA_SOURCE_PACKAGE))
        assertEquals("voicenote_watched_note.m4a_" +
            VoiceNoteFilter.watchedArrivalSalt(3_000L).toString(36),
            serviceIntent.getStringExtra(TaskerRequestReceiver.EXTRA_TASK_ID))
        assertEquals(InferenceService.SOURCE_VOICE_NOTE,
            serviceIntent.getStringExtra(InferenceService.EXTRA_SOURCE))
    }

    /**
     * TASK-1055 (GH #191): re-copying the same filename into the watched
     * folder is a NEW arrival: the task id must differ so the completed-
     * row dedup does not swallow the re-transcription; a double event of
     * one arrival must keep ONE id so it still collapses.
     */
    @Test
    fun `a watched re-copy gets a new task id while one arrival's double events share it`() {
        val t = impl(resolved("/local/n.m4a"))
        fun idAt(stamp: Long) = t.serviceIntent(
            "/local/n.m4a", "/storage/emulated/0/Music/Signal/note.m4a",
            source = VoiceNoteSource.WATCHED_FOLDER, detectedAtMs = stamp)
            .getStringExtra(TaskerRequestReceiver.EXTRA_TASK_ID)!!
        val first = idAt(10_000L)
        assertEquals("one arrival's double events share the id", first, idAt(11_999L))
        assertNotEquals("a re-copy past the window is a new row", first, idAt(120_000L))
        // The WhatsApp sources keep the pure path key (redelivery dedup).
        val wa = t.serviceIntent("/local/n.opus", "/tree/202642/PTT-1.opus", detectedAtMs = 1L)
            .getStringExtra(TaskerRequestReceiver.EXTRA_TASK_ID)!!
        val waAgain = t.serviceIntent("/local/n.opus", "/tree/202642/PTT-1.opus", detectedAtMs = 999_999L)
            .getStringExtra(TaskerRequestReceiver.EXTRA_TASK_ID)!!
        assertEquals("WhatsApp ids stay time-independent", wa, waAgain)
    }

    /**
     * TASK-1055 (code-review round): the arrival-salted id must be ONE
     * derivation across the whole enqueue path, pinned END TO END: the id
     * the 842 guard checks and the id the dispatched intent carries must
     * be the same string, or the guard queries an id no row ever holds
     * (the 0L-default bug this round caught). Driven through enqueue,
     * not serviceIntent, so the production threading is what's pinned.
     */
    @Test
    fun `the watched guard and the dispatched intent key the same arrival id`() = runBlocking {
        // The impl() helper shape: a resolving tree grant, a fresh identity
        // cache, and a guard that records what it checked.
        val checked = mutableListOf<String>()
        val transcriber = VoiceNoteAutoTranscriber(
            context,
            mockk<VoiceNoteTreeGrant> {
                coEvery { resolve(any(), any(), any(), any()) } returns
                resolved("/local/n.m4a")
            },
            mockk<AudioPreprocessor>(),
            VoiceNoteIdentityCache(),
            mockk<VoiceNoteDuplicateGuard> {
                coEvery { alreadyTranscribed(capture(checked)) } returns false
                // hashOf stays REAL: the local path does not exist, so it
                // returns null, which the enqueue path handles by design.
            },
            mockk<VoiceNoteSkipLedger>(relaxed = true),
        )
        transcriber.enqueue(
            "/storage/emulated/0/Music/Signal/note.m4a",
            detectedAtMs = 3_000L,
            treeUri = "content://tree/x",
            source = VoiceNoteSource.WATCHED_FOLDER, preCopyGate = null, incomingOnly = false)
        val dispatched = shadowOf(context.applicationContext as android.app.Application)
            .nextStartedService.getStringExtra(TaskerRequestReceiver.EXTRA_TASK_ID)!!
        assertEquals("the guard's checked id IS the dispatched id (one derivation)",
            checked.single(), dispatched)
        assertEquals("the id carries the 3s arrival bucket, not the 0L default",
            "voicenote_watched_note.m4a_" + VoiceNoteFilter.watchedArrivalSalt(3_000L).toString(36),
            dispatched)
    }

    /**
     * TASK-966: no sender-label resolution for this source. The cache is
     * armed (accepting, one in-window candidate for the empty package) so
     * a regression that reaches the matcher is observable: the candidate
     * lookup is the matcher's first move, pinned to zero calls here, and
     * without the skip every watched note would also stall the serial
     * collector 2s in the matcher's race window.
     */
    @Test
    fun `a watched-folder enqueue never touches the identity matcher`() = runBlocking {
        val cache = io.mockk.mockk<VoiceNoteIdentityCache>()
        io.mockk.every { cache.accepting } returns true
        io.mockk.every { cache.unconsumedForPackage(any()) } returns listOf(
            com.antivocale.app.receiver.VoiceNoteIdentityExtractor.VoiceNote(
                packageName = "org.thoughtcrime.securems", sender = "Signal sender",
                durationSeconds = 6, postedAtMs = 1_000))
        val transcriber = VoiceNoteAutoTranscriber(
            context,
            mockk {
                coEvery { resolve(any(), any(), any(), any()) } returns
                resolved("/local/n.m4a")
            },
            mockk<AudioPreprocessor>(),
            cache,
            mockk { coEvery { alreadyTranscribed(any()) } returns false },
            mockk<VoiceNoteSkipLedger>(relaxed = true),
        )
        val outcome = transcriber.enqueue(
            "/storage/emulated/0/Music/Signal/note.m4a", 1_000L,
            treeUri = "content://tree/watched", source = VoiceNoteSource.WATCHED_FOLDER,
            preCopyGate = null, incomingOnly = false)
        assertEquals(VoiceNoteAutoTranscriber.EnqueueOutcome.ENQUEUED, outcome)
        io.mockk.verify(exactly = 0) { cache.unconsumedForPackage(any()) }
    }

    @Test
    fun `a Business enqueue dedups and resolves under its own source`() = runBlocking {
        impl(resolveResult = unresolved).enqueue(
            "/w4b/PTT-1.opus", 1_000L, treeUri = "content://tree/w4b",
            source = VoiceNoteSource.WHATSAPP_BUSINESS, preCopyGate = null, incomingOnly = false)
        assertEquals(listOf("voicenote_w4b_PTT-1.opus"), checkedTaskIds)
        assertEquals(listOf(VoiceNoteSource.WHATSAPP_BUSINESS), resolvedSources)
        assertEquals(listOf<String?>("content://tree/w4b"), resolvedUris)
    }

    @Test
    fun `a WhatsApp enqueue keeps the original task id`() = runBlocking {
        // Regression: completed rows written before Business support must
        // keep deduping (an id change would re-transcribe them).
        impl(resolveResult = unresolved).enqueue("/w/PTT-1.opus", 1_000L, treeUri = "content://tree/wa", preCopyGate = null, incomingOnly = false)
        assertEquals(listOf("voicenote_PTT-1.opus"), checkedTaskIds)
        assertEquals(listOf(VoiceNoteSource.WHATSAPP), resolvedSources)
    }

    @Test
    fun `a labeled note carries the sender, an unlabeled one carries no extra`() {
        val impl = impl(resolved("/local/n.opus"))
        assertEquals(
            "Anna",
            impl.serviceIntent("/local/n.opus", "/w/PTT-1.opus", senderName = "Anna", detectedAtMs = 1L)
                .getStringExtra(InferenceService.EXTRA_SENDER_NAME))
        assertNull(
            impl.serviceIntent("/local/n.opus", "/w/PTT-1.opus", detectedAtMs = 1L)
                .getStringExtra(InferenceService.EXTRA_SENDER_NAME))
    }

    @Test
    fun `a note already transcribed is silently deduped`() = runBlocking {
        // TASK-842: WhatsApp re-delivering a completed note (redownload,
        // folder scan) must not re-run the transcription; the guard skips
        // BEFORE the grant resolve, so an already-transcribed note costs
        // nothing.
        impl(resolveResult = resolved("/local/n.opus"), alreadyTranscribed = true)
            .enqueue("/w/PTT-1.opus", 1_000L, treeUri = "content://tree/test", preCopyGate = null, incomingOnly = false)
        assertEquals(
            "no service may start for a deduped note",
            null,
            shadowOf(context.applicationContext as android.app.Application).nextStartedService)
    }

    @Test
    fun `an unresolvable note enqueues nothing`() = runBlocking {
        // resolve returns Unresolved (no grant, folder moved, file deleted,
        // or a retryable refusal since TASK-1130): the retryable
        // skip, and nothing may start. The outcome stays UNRESOLVABLE so
        // the consumed-mark never drops the note; notification redelivery
        // re-offers it.
        val outcome = impl(resolveResult = unresolved)
            .enqueue("/gone/PTT-1.opus", 1_000L, treeUri = "content://tree/test", preCopyGate = null, incomingOnly = false)
        assertEquals(VoiceNoteAutoTranscriber.EnqueueOutcome.UNRESOLVABLE, outcome)
        assertEquals(
            "no service may start for an unresolvable note",
            null,
            shadowOf(context.applicationContext as android.app.Application).nextStartedService)
    }

    @Test
    fun `a gate-refused note reports the distinct terminal outcome`() = runBlocking {
        // TASK-1129 review F3: the pre-copy refusal is terminal, never the
        // same shape as a stale note; nothing may start either way.
        val outcome = impl(resolveResult = refused)
            .enqueue("/w/PTT-marathon.opus", 1_000L, treeUri = "content://tree/test", preCopyGate = null, incomingOnly = false)
        assertEquals(VoiceNoteAutoTranscriber.EnqueueOutcome.REFUSED, outcome)
        assertEquals(
            "no service may start for a refused note",
            null,
            shadowOf(context.applicationContext as android.app.Application).nextStartedService)
    }

    /**
     * The voice-note arm's visible trace for a terminal refusal: since the
     * heap-only duration verdict fires on real heaps, a refused note
     * leaves no row (nothing was enqueued) and the consumed
     * notification-mark never re-delivers it, so the self-replacing
     * summary is the ONLY trace. The folder worker's shape (builder,
     * channel) with the note arm's own string, on its own reserved slot.
     */
    @Test
    fun `a gate-refused note posts the self-replacing refused summary`() = runBlocking {
        impl(resolveResult = refused)
            .enqueue("/w/PTT-marathon.opus", 1_000L, treeUri = "content://tree/test", preCopyGate = null, incomingOnly = false)

        val posted = shadowNm().getNotification(
            VoiceNoteAutoTranscriber.REFUSED_SUMMARY_NOTIFICATION_ID)
        assertEquals(
            "the summary names the feature that consumed the note",
            context.getString(com.antivocale.app.R.string.voice_note_detection_title),
            posted.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        assertEquals(
            "the note arm's own string, count 1 baked per refusal event (never the folder wording)",
            context.getString(com.antivocale.app.R.string.voice_note_refused_note),
            posted.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
        assertEquals(
            com.antivocale.app.util.AppNotificationChannel.INTERRUPTED_RUNS.id, posted.channelId)
    }

    /** The summary is the refusal arm's alone: every other outcome keeps
     *  its existing surface (a dispatched service, the dedup silence, the
     *  unresolvable skip) and posts nothing at the reserved slot. */
    @Test
    fun `an enqueued, deduped or unresolvable note posts no refused summary`() = runBlocking {
        impl(resolveResult = resolved("/local/n.opus"))
            .enqueue("/w/PTT-1.opus", 1_000L, treeUri = "content://tree/test", preCopyGate = null, incomingOnly = false)
        assertNull(shadowNm().getNotification(VoiceNoteAutoTranscriber.REFUSED_SUMMARY_NOTIFICATION_ID))

        impl(resolveResult = unresolved)
            .enqueue("/gone/PTT-1.opus", 1_000L, treeUri = "content://tree/test", preCopyGate = null, incomingOnly = false)
        assertNull(shadowNm().getNotification(VoiceNoteAutoTranscriber.REFUSED_SUMMARY_NOTIFICATION_ID))

        impl(resolveResult = resolved("/local/n.opus"), alreadyTranscribed = true)
            .enqueue("/w/PTT-1.opus", 1_000L, treeUri = "content://tree/test", preCopyGate = null, incomingOnly = false)
        assertNull(shadowNm().getNotification(VoiceNoteAutoTranscriber.REFUSED_SUMMARY_NOTIFICATION_ID))
    }

    private fun shadowNm() =
        shadowOf(context.getSystemService(android.app.NotificationManager::class.java))
}
