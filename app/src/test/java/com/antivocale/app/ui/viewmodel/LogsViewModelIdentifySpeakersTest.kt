package com.antivocale.app.ui.viewmodel

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.receiver.TaskerRequestReceiver
import com.antivocale.app.service.InferenceEnqueue
import com.antivocale.app.service.InferenceService
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.TranscriptionLanguagePolicy
import com.antivocale.app.transcription.staticRegistry
import io.mockk.CapturingSlot
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1060.6: the History row's identify-speakers action is the ordinary
 * retranscribe enqueue with the speaker pass FORCED on for that one
 * request and the row's stored pin as the transient override when it is
 * CONCRETE (TASK-1417 #2: an auto sentinel replays with NO override, so
 * the user's current pin answers on the active engine). The
 * pins: the intent carries EXTRA_SPEAKER_LABELS=true + the pin + the
 * retranscribe source; a count-hint re-run leaves the new extra absent;
 * the missing-file probe refuses before any enqueue (the same toast path
 * reTranscribe uses). The intent shape rides the InferenceEnqueue seam,
 * the SubtitleChoiceForwardingTest idiom; the ViewModel/long-audio-gate
 * stand-up rides the LogsViewModelBatchIntakeTest one (real unconfined
 * Main, the ordered teardown harness).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LogsViewModelIdentifySpeakersTest : ViewModelTeardownTest() {

    private lateinit var manager: TranscriptionBackendManager
    private lateinit var viewModel: LogsViewModel
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var audioFile: File

    // A field (not the constructor default) so the harness cancels it.
    private val appScope = register(CoroutineScope(SupervisorJob() + Dispatchers.IO))

    @Before
    fun setUp() {
        // Real unconfined Main: identifySpeakers launches into
        // viewModelScope and the dispatch is observable through the
        // InferenceEnqueue capture without a dispatcher swap.
        Dispatchers.setMain(Dispatchers.Unconfined)
        audioFile = File.createTempFile("identify-row", ".wav")
        manager = mockk(relaxed = true) {
            every { activeBackendId } returns MutableStateFlow("sherpa-onnx")
            coEvery { gateInputsFor(any(), any()) } returns null
        }
        viewModel = register(LogsViewModel(
            manager,
            mockk<LogDao>(relaxed = true),
            stubPreferencesManager(),
            staticRegistry(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            orchestrator = mockk(relaxed = true),
            duplicateGuard = mockk(relaxed = true),
            appScope = appScope,
            transcriptTextStore = viewModelPartsStore(),
        ))
        mockkObject(InferenceEnqueue)
        every { InferenceEnqueue.start(any(), any()) } returns
            InferenceEnqueue.Outcome.Started
    }

    /** Mock-free leftover reclaim, after the ordered harness teardown. */
    @After
    fun cleanFile() {
        audioFile.delete()
    }

    private fun row(
        filePath: String? = audioFile.absolutePath,
        languagePin: String? = "it",
    ) = LogEntry(
        taskId = "t", type = LogEntry.Type.AUDIO, status = LogEntry.Status.SUCCESS,
        result = "text", filePath = filePath, languagePin = languagePin
    )

    /** The dispatch lands on an IO-thread continuation (the long-audio
     *  gate's withContext(IO) hop), so the capture is awaited, not assumed
     *  synchronous. The slot is the test's own: the stub captured into it. */
    private suspend fun capturedIntent(slot: CapturingSlot<Intent>): Intent {
        withTimeout(10_000) {
            while (!slot.isCaptured) delay(10)
        }
        verify(exactly = 1) { InferenceEnqueue.start(any(), any()) }
        return slot.captured
    }

    @Test
    fun `identify speakers forces the pass and carries the row language pin`() = runBlocking {
        val slot = slot<Intent>()
        every { InferenceEnqueue.start(any(), capture(slot)) } returns
            InferenceEnqueue.Outcome.Started

        viewModel.identifySpeakers(row(), context)

        val service = capturedIntent(slot)
        assertTrue(service.getBooleanExtra(InferenceService.EXTRA_SPEAKER_LABELS, false))
        assertEquals("it", service.getStringExtra(InferenceService.EXTRA_LANGUAGE_OVERRIDE))
        assertEquals(
            InferenceService.SOURCE_RETRANSCRIBE,
            service.getStringExtra(InferenceService.EXTRA_SOURCE))
        assertEquals(
            audioFile.absolutePath,
            service.getStringExtra(TaskerRequestReceiver.EXTRA_FILE_PATH))
        assertEquals(InferenceService::class.java.name, service.component?.className)
    }

    @Test
    fun `a stored auto pin replays with no language override so the current pin decides`() = runBlocking {
        val slot = slot<Intent>()
        every { InferenceEnqueue.start(any(), capture(slot)) } returns
            InferenceEnqueue.Outcome.Started

        // TASK-1417 #2: since TASK-1409 B1-fix4 the row's "auto" means
        // either "no pin" or "the row's model could not apply one", and the
        // stored value cannot tell the two apart. Replaying it as an
        // EXPLICIT auto forced detection over a different active engine
        // even when the user's current pin would apply; an auto row must
        // replay with NO override, so the live preference answers.
        viewModel.identifySpeakers(row(languagePin = TranscriptionLanguagePolicy.PREF_AUTO), context)

        val service = capturedIntent(slot)
        assertTrue(service.getBooleanExtra(InferenceService.EXTRA_SPEAKER_LABELS, false))
        assertNull(service.getStringExtra(InferenceService.EXTRA_LANGUAGE_OVERRIDE))
    }

    @Test
    fun `a stored system pin replays with no language override too`() = runBlocking {
        val slot = slot<Intent>()
        every { InferenceEnqueue.start(any(), capture(slot)) } returns
            InferenceEnqueue.Outcome.Started

        // The guard must ride the policy's own sentinel set, not a
        // re-spelled "auto" literal: a stored "system" (a hand-edited or
        // very old backup import; the codec stores the string verbatim)
        // is an auto sentinel too.
        viewModel.identifySpeakers(row(languagePin = TranscriptionLanguagePolicy.PREF_SYSTEM), context)

        val service = capturedIntent(slot)
        assertNull(service.getStringExtra(InferenceService.EXTRA_LANGUAGE_OVERRIDE))
    }

    @Test
    fun `a legacy null pin replays with no language override either`() = runBlocking {
        val slot = slot<Intent>()
        every { InferenceEnqueue.start(any(), capture(slot)) } returns
            InferenceEnqueue.Outcome.Started

        viewModel.identifySpeakers(row(languagePin = null), context)

        val service = capturedIntent(slot)
        assertNull(service.getStringExtra(InferenceService.EXTRA_LANGUAGE_OVERRIDE))
    }

    @Test
    fun `count-hint re-run leaves the pass-force extra absent`() = runBlocking {
        val slot = slot<Intent>()
        every { InferenceEnqueue.start(any(), capture(slot)) } returns
            InferenceEnqueue.Outcome.Started

        viewModel.reTranscribeWithSpeakerCount(row(), 3, context)

        val service = capturedIntent(slot)
        assertFalse(service.getBooleanExtra(InferenceService.EXTRA_SPEAKER_LABELS, false))
        assertEquals(3, service.getIntExtra(InferenceService.EXTRA_SPEAKER_COUNT_HINT, 0))
    }

    @Test
    fun `missing audio file refuses before any enqueue`() = runBlocking {
        viewModel.identifySpeakers(row(filePath = "/nonexistent/row.wav"), context)
        // The file probe runs synchronously under Unconfined Main; one hop
        // is a generous settle before the refusal is asserted.
        delay(100)
        verify(exactly = 0) { InferenceEnqueue.start(any(), any()) }
    }
}
