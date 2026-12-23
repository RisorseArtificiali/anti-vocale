package com.antivocale.app.ui.viewmodel

import android.content.Context
import android.net.Uri
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.VoiceNoteDuplicateGuard
import com.antivocale.app.receiver.SubtitleChoice
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.staticRegistry
import com.antivocale.app.util.LocaleManager
import com.antivocale.app.util.SharedAudioHandler
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-927 review V1: the multi pick's serialization. Two files in one pick
 * must not race for the single-slot [LogsViewModel.pendingBrowseDuplicate]:
 * file 2's intake reaches the duplicate guard only after file 1's dialog
 * resolves. Without the gate the second pending state overwrote the first
 * and the first file's dialog (and its enqueue) was lost silently.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LogsViewModelBatchIntakeTest : ViewModelTeardownTest() {

    private lateinit var viewModel: LogsViewModel
    private val duplicateGuard: VoiceNoteDuplicateGuard = mockk(relaxed = true)
    private val transcriptionBackendManager: TranscriptionBackendManager = mockk(relaxed = true)

    // A field (not the constructor default) so the harness cancels it.
    private val appScope = register(CoroutineScope(SupervisorJob() + Dispatchers.IO))

    @Before
    fun setup() {
        // Real unconfined Main: the intake hops are stubbed to instant work,
        // so the test can synchronize on the pending state itself. The
        // ViewModel's IO hops ride the injected ioDispatcher (Unconfined
        // here, TASK-1147): no wait depends on real pool latency, and the
        // wall budgets below are pure deadlock tripwires.
        Dispatchers.setMain(Dispatchers.Unconfined)
        mockkObject(SharedAudioHandler)
        mockkObject(LocaleManager)
        every { LocaleManager.updateContextLocale(any()) } answers { firstArg() }
        every {
            SharedAudioHandler.copyToAppStorage(any(), any(), any(), any())
        } returns SharedAudioHandler.CopyResult.Success("/tmp/browse-copy")
        // The reclaim helper must run for real or the TASK-934 deletion
        // test would assert against a no-op stub.
        every { SharedAudioHandler.deleteStagedCopy(any()) } answers { callOriginal() }
        coEvery { duplicateGuard.hashOnIo(any()) } returns "hash"
        coEvery { duplicateGuard.lookup(any(), any(), any(), any()) } returnsMany listOf(
            hit("task-1", "model-a"),
            hit("task-2", "model-b"),
        )
        // The ViewModel's own UI reads collect this StateFlow; a real flow
        // keeps them deterministic (the relaxed mock's flow never emits).
        every { transcriptionBackendManager.activeBackendId } returns
            MutableStateFlow<String?>(null)
        // TASK-1129: the copy-time gate reads the SELECTED preference (the
        // fake answers blank/auto, which the real registry resolves to no
        // descriptor); the manager answers null so the probe is skipped and
        // the 4-arg copy stubs below keep matching a null fifth argument.
        coEvery { transcriptionBackendManager.gateInputsFor(any(), any()) } returns null
        viewModel = buildViewModel(Dispatchers.Unconfined)
    }

    /** The shared construction; the ioDispatcher is the knob TASK-1147 added
     *  (Unconfined for deterministic inline hops, the real pool for the
     *  production-topology tripwire). The collaborator defaults exist so
     *  special-cased tests (the gated 1129 one) override only what differs:
     *  ONE site owns the full parameter list. */
    private fun buildViewModel(
        ioDispatcher: kotlinx.coroutines.CoroutineDispatcher,
        backendManager: TranscriptionBackendManager = transcriptionBackendManager,
        registry: BackendRegistry = staticRegistry(),
        prefs: PreferencesManager = stubPreferencesManager(),
    ): LogsViewModel = register(LogsViewModel(
        backendManager,
        mockk(relaxed = true),
        prefs,
        registry,
        mockk(relaxed = true),
        mockk(relaxed = true),
        mockk(relaxed = true),
        mockk(relaxed = true),
        orchestrator = mockk(relaxed = true),
        duplicateGuard = duplicateGuard,
        appScope = appScope,
        transcriptTextStore = viewModelPartsStore(),
        ioDispatcher = ioDispatcher,
    ))

    /** Mock-free leftovers reclaim, after the ordered harness teardown. */
    override fun afterTeardown() {
        stagedFile?.delete()
        stagedFile = null
    }

    private fun hit(existingTaskId: String, modelName: String) =
        VoiceNoteDuplicateGuard.DuplicateHit(
            existingTaskId = existingTaskId,
            modelName = modelName,
            contentHash = "hash",
        )

    /** Pins a non-duplicate file's intake completion at the subtitle probe
     *  (the F5 boundary): the probe call is the observable we assert on. */
    private fun stubSubtitleProbe() {
        mockkObject(SubtitleChoice)
        every {
            SubtitleChoice.offerIfTracks(any(), any(), any(), any(), any(), any(), any())
        } returns true
    }

    /** The ViewModel's error path guards on subscriptionCount > 0 before
     *  emitting (it skips orphans). On a slow CI runner the runBlocking
     *  event loop may not have dispatched the collector's launch before
     *  transcribeLocalFiles fires the error, so the emission is skipped
     *  and first() never returns. Yielding here gives the event loop one
     *  scheduling quantum to run the collector's subscription before the
     *  caller starts the work that emits (the root-cause fix for the CI
     *  flake). */
    private suspend fun awaitSubscribedReport(scope: kotlinx.coroutines.CoroutineScope): kotlinx.coroutines.Job {
        val job = scope.launch { viewModel.historyError.first() }
        kotlinx.coroutines.yield()
        return job
    }

    @Test
    fun `second file's intake waits for the first dialog to resolve`() = runBlocking {
        // Fable review on TASK-1147: this ONE serialization test stays on
        // the REAL pool (the suite's other intakes ride injected Unconfined,
        // so nothing else exercises the production cross-thread topology).
        // It is also the historical CI flake surface, now the tripwire for
        // any third cause the inline variant could hide.
        val realPoolVm = buildViewModel(Dispatchers.IO)
        val uris = listOf(Uri.parse("content://picker/1"), Uri.parse("content://picker/2"))

        realPoolVm.transcribeLocalFiles(mockk(relaxed = true), uris)

        // TASK-960: the wall budgets are 30s because the CI fdroid runner
        // reds a 5s budget under load while the test logic is correct (4/4
        // green in isolation on the same HEAD). The leak half of TASK-960
        // landed as the teardown scope cancels; these budgets stay raised
        // for the slow-runner half (a real deadlock still fails in 30s).
        // File 1 owns the single dialog slot...
        val first = withTimeout(30_000) {
            realPoolVm.pendingBrowseDuplicate.first { it != null }
        }
        assertEquals("model-a", first?.modelName)

        // ...and file 2 cannot take the slot until it is dismissed (the
        // pick arm: clear without reprocess).
        realPoolVm.clearPendingBrowseDuplicate()
        val second = withTimeout(30_000) {
            realPoolVm.pendingBrowseDuplicate.first { it?.modelName == "model-b" }
        }
        assertEquals("model-b", second?.modelName)
    }

    @Test
    fun `a second batch queues behind an unresolved first batch`() = runBlocking {
        viewModel.transcribeLocalFiles(mockk(relaxed = true), listOf(Uri.parse("content://picker/1")))
        val first = withTimeout(30_000) {
            viewModel.pendingBrowseDuplicate.first { it != null }
        }
        assertEquals("model-a", first?.modelName)

        // Review W1/Y6: a second pick's DUPLICATE queues on the shared
        // intake lock behind the first dialog (fresh files proceed; the
        // "fresh file proceeds" test pins that half).
        viewModel.transcribeLocalFiles(mockk(relaxed = true), listOf(Uri.parse("content://picker/2")))
        // Inline hops: batch 2's intake suspends at the contended intakeMutex
        // before transcribeLocalFiles returns, so the slot is model-a with no
        // timed sleep (code-review: the delay was the timed-wait class the
        // dispatcher injection set out to eliminate).
        assertEquals("model-a", viewModel.pendingBrowseDuplicate.value?.modelName)

        viewModel.clearPendingBrowseDuplicate()
        val second = withTimeout(30_000) {
            viewModel.pendingBrowseDuplicate.first { it?.modelName == "model-b" }
        }
        assertEquals("model-b", second?.modelName)
    }

    @Test
    fun `a throwing intake is reported, not only logged`() = runBlocking {
        coEvery {
            SharedAudioHandler.copyToAppStorage(any(), any(), any(), any())
        } throws RuntimeException("fgs start refused")
        val report = awaitSubscribedReport(this)

        viewModel.transcribeLocalFiles(mockk(relaxed = true), listOf(Uri.parse("content://picker/1")))
        // The stubbed context resolves the message to an empty string; the
        // emission itself is the behavior under test.
        withTimeout(30_000) { report.join() }
    }

    @Test
    fun `a second batch's fresh file proceeds while a first dialog pends`() = runBlocking {
        // Batch 1's file is a duplicate, batch 2's file is not.
        coEvery { duplicateGuard.lookup(any(), any(), any(), any()) } returnsMany listOf(
            hit("task-1", "model-a"),
            null,
        )
        stubSubtitleProbe()

        viewModel.transcribeLocalFiles(mockk(relaxed = true), listOf(Uri.parse("content://picker/1")))
        withTimeout(30_000) { viewModel.pendingBrowseDuplicate.first { it != null } }

        // Review Y6: the second pick's fresh file must not queue behind the
        // pending dialog (the whole-pass lock used to park it there).
        viewModel.transcribeLocalFiles(mockk(relaxed = true), listOf(Uri.parse("content://picker/2")))
        withTimeout(30_000) {
            verify(timeout = 10_000) {
                SubtitleChoice.offerIfTracks(
                    any(), any(), eq("/tmp/browse-copy"), any(), any(), any(), any())
            }
        }
        // ...and the pending dialog was not displaced.
        assertEquals("model-a", viewModel.pendingBrowseDuplicate.value?.modelName)
    }

    @Test
    fun `empty pick is a no-op`() = runBlocking {
        viewModel.transcribeLocalFiles(mockk<Context>(relaxed = true), emptyList())
        assertEquals(null, viewModel.pendingBrowseDuplicate.value)
    }

    /**
     * TASK-1129: the browse copy resolves the gate from the SELECTED
     * preference backend (the one the orchestrator resolves for the
     * override-less enqueue), so a copy right after a backend switch cannot
     * ride a stale resident engine's facts. The observable is the value the
     * copy call receives; the same suite's other intake tests (blank
     * selection) pin the null-gate fallback, because their 4-arg stubs only
     * match a null fifth argument.
     */
    @Test
    fun `the browse copy carries the selected backend's pre-copy gate`() = runBlocking {
        val gateManager: TranscriptionBackendManager = mockk(relaxed = true)
        val registry: BackendRegistry = mockk()
        every { registry.byBackendId("whisper") } returns mockk {
            every { modelPathFlow(any()) } returns flowOf(null)
        }
        // The ViewModel's own UI reads still collect the resident StateFlow;
        // the GATE reads the SELECTED preference flow (helper stub + override,
        // never a bare relaxed mock: see stubPreferencesManager's KDoc).
        every { gateManager.activeBackendId } returns MutableStateFlow("whisper")
        val gatePrefs: PreferencesManager = stubPreferencesManager()
        every { gatePrefs.transcriptionBackend } returns MutableStateFlow("whisper")
        coEvery {
            gateManager.gateInputsFor("whisper", null)
        } returns TranscriptionBackendManager.GateInputs(
            maxChunkDurationSeconds = 30, forcesVadAlignedChunking = false)
        val expectedGate = SharedAudioHandler.PreCopyDurationGate(
            forcesVadAlignedChunking = false, maxChunkDurationSeconds = 30)
        every {
            SharedAudioHandler.copyToAppStorage(any(), any(), any(), any(), expectedGate)
        } returns SharedAudioHandler.CopyResult.Success("/tmp/browse-copy")
        val gatedVm = buildViewModel(
            Dispatchers.Unconfined,
            backendManager = gateManager,
            registry = registry,
            prefs = gatePrefs,
        )

        gatedVm.transcribeLocalFiles(mockk(relaxed = true), listOf(Uri.parse("content://picker/1")))
        withTimeout(30_000) { gatedVm.pendingBrowseDuplicate.first { it != null } }

        verify(exactly = 1) {
            SharedAudioHandler.copyToAppStorage(any(), any(), any(), any(), expectedGate)
        }
    }

    /** A duplicate dialog over a REAL temp file, so the Open arm's deletion
     *  (TASK-934) has something observable to reclaim. Removed in
     *  afterTeardown. */
    private var stagedFile: java.io.File? = null

    private fun stagedRealFile(): java.io.File {
        val staged = kotlin.io.path.createTempFile("task934").toFile()
        staged.writeText("x")
        stagedFile = staged
        every {
            SharedAudioHandler.copyToAppStorage(any(), any(), any(), any())
        } returns SharedAudioHandler.CopyResult.Success(staged.absolutePath)
        return staged
    }

    @Test
    fun `TASK-934 the open arm deletes the staged copy`() = runBlocking {
        val staged = stagedRealFile()
        viewModel.transcribeLocalFiles(mockk(relaxed = true), listOf(Uri.parse("content://picker/1")))
        val pending = withTimeout(30_000) { viewModel.pendingBrowseDuplicate.first { it != null } }!!

        viewModel.onBrowseDuplicateOpen(pending)
        withTimeout(30_000) {
            while (staged.exists()) delay(20)
        }
        assertEquals(null, viewModel.pendingBrowseDuplicate.value)
    }

    @Test
    fun `TASK-934 the reprocess arm keeps the staged copy for the enqueue`() = runBlocking {
        val staged = stagedRealFile()
        stubSubtitleProbe()
        viewModel.transcribeLocalFiles(mockk(relaxed = true), listOf(Uri.parse("content://picker/1")))
        val hit = withTimeout(30_000) { viewModel.pendingBrowseDuplicate.first { it != null } }!!

        viewModel.reprocessPendingBrowseDuplicate(hit)
        withTimeout(30_000) {
            verify(timeout = 10_000) {
                SubtitleChoice.offerIfTracks(
                    any(), any(), eq(staged.absolutePath), any(), any(), any(), any())
            }
        }
        // The probe owns the request (stubbed true) and the file survives
        // for the flow that consumes it.
        assertTrue(staged.exists())
    }

    /** TASK-1147 (fable review): the Reprocess arm resumes the request only
     *  when THIS dialog still owns the slot, so a double tap before the
     *  recomposition removes the dialog enqueues once, not twice. */
    @Test
    fun `a double tap on reprocess enqueues the request once`() = runBlocking {
        stubSubtitleProbe()
        viewModel.transcribeLocalFiles(mockk(relaxed = true), listOf(Uri.parse("content://picker/1")))
        val hit = withTimeout(30_000) { viewModel.pendingBrowseDuplicate.first { it != null } }!!

        viewModel.reprocessPendingBrowseDuplicate(hit)
        viewModel.reprocessPendingBrowseDuplicate(hit)
        withTimeout(30_000) {
            verify(timeout = 10_000, exactly = 1) {
                SubtitleChoice.offerIfTracks(
                    any(), any(), eq("/tmp/browse-copy"), any(), any(), any(), any())
            }
        }
    }

    /** TASK-1147 (fable review): a stale reprocess tap after the slot was
     *  dismissed is a full no-op: no enqueue, no slot resurrection. */
    @Test
    fun `a stale reprocess tap after the slot cleared is a no-op`() = runBlocking {
        stubSubtitleProbe()
        viewModel.transcribeLocalFiles(mockk(relaxed = true), listOf(Uri.parse("content://picker/1")))
        val hit = withTimeout(30_000) { viewModel.pendingBrowseDuplicate.first { it != null } }!!

        viewModel.clearPendingBrowseDuplicate()
        viewModel.reprocessPendingBrowseDuplicate(hit)

        assertEquals(null, viewModel.pendingBrowseDuplicate.value)
        verify(exactly = 0) {
            SubtitleChoice.offerIfTracks(any(), any(), any(), any(), any(), any(), any())
        }
    }

    /** Code-review on TASK-1147: the dismissal-order contract must be pinned
     *  through the REPROCESS arm too, not only the plain clear. A two-file
     *  pick where file 1's dialog is answered with Reprocess must let file
     *  2's pending state land (the pre-1147 complete-first order clobbered
     *  exactly this through either arm). */
    @Test
    fun `reprocess on a two-file pick lets the queued file's dialog land`() = runBlocking {
        stubSubtitleProbe()
        viewModel.transcribeLocalFiles(
            mockk(relaxed = true),
            listOf(Uri.parse("content://picker/1"), Uri.parse("content://picker/2")))
        val first = withTimeout(30_000) { viewModel.pendingBrowseDuplicate.first { it != null } }!!
        assertEquals("model-a", first.modelName)

        viewModel.reprocessPendingBrowseDuplicate(first)
        // File 1's request resumed past the guard...
        withTimeout(30_000) {
            verify(timeout = 10_000) {
                SubtitleChoice.offerIfTracks(
                    any(), any(), eq("/tmp/browse-copy"), any(), any(), any(), any())
            }
        }
        // ...and file 2's dialog took the slot intact.
        val second = withTimeout(30_000) {
            viewModel.pendingBrowseDuplicate.first { it?.modelName == "model-b" }
        }
        assertEquals("model-b", second?.modelName)
    }
}
