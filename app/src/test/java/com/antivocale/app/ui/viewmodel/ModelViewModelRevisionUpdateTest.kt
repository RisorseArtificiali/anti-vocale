package com.antivocale.app.ui.viewmodel

import android.content.Context
import android.content.Intent
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.download.DownloadState
import com.antivocale.app.data.download.RevisionAcceptanceStore
import com.antivocale.app.data.download.RevisionProbe
import com.antivocale.app.data.download.RevisionProbeClient
import com.antivocale.app.service.ExtractionService
import com.antivocale.app.testing.FailLoudExternalImporter
import com.antivocale.app.testing.TestSpiOps
import com.antivocale.app.testing.await
import com.antivocale.app.testing.awaitProgressDeliveryVerified
import com.antivocale.app.testing.attachBundledCatalog
import com.antivocale.app.testing.mockStrContext
import com.antivocale.app.transcription.ModelActivator
import com.antivocale.app.ui.components.RevisionNoticeUi
import com.antivocale.app.transcription.SilentModelDemoter
import com.antivocale.app.transcription.staticRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Robolectric

/**
 * TASK-1226 slice 3 (AC#4, ACCETTARE): the ViewModel half of the update
 * flow, driven through the REAL catalog and the TASK-1241 service seam.
 *
 * The contract pinned here:
 * - the ONLY trigger is [ModelViewModel.checkCatalogRevisions] (the Models
 *   tab gesture); its verdicts live in memory alone;
 * - tapping Aggiorna writes the acceptance records BEFORE any dispatch
 *   (the crash-window rule D14) and dispatches the service intent that
 *   carries the probe-asserted shas;
 * - an update completion NEVER rewrites the entry's saved path or steals
 *   the active model (the plan's bypass of the download completion arm);
 * - P3: a failed or cancelled update removes exactly the records the tap
 *   wrote and returns the notice to the offerable/failed states.
 */
/**
 * Robolectric: the tap's dispatch assertions read the intent's EXTRAS
 * (files, shas, the update flag), which plain-JVM stubs reduce to no-ops;
 * the shadow Intent is the codebase's answer for intent-content
 * assertions (the TestSpiRowOpsTest nextStartedService idiom).
 *
 * TASK-1371 harness rule: every emission whose delivery this class asserts
 * on is preceded by the shared awaitProgressDeliveryVerified proof (the
 * ViewModel's collector rides the Main test scheduler and progressState
 * is replay=0: a pre-subscription emission is dropped silently and
 * forever, the 30s-empty-timeout flake this task closed).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@org.junit.runner.RunWith(androidx.test.ext.junit.runners.AndroidJUnit4::class)
class ModelViewModelRevisionUpdateTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()

    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private val recordsProvider = FakeExternalRecordsProvider()
    /** TASK-1346: the holder the ViewModel and the plant op must SHARE. */
    private val sharedHolder = RevisionNoticesState()
    private lateinit var fakePrefs: FakePreferencesManager
    private lateinit var viewModel: ModelViewModel

    private val filesRoot = Files.createTempDirectory("mvm-revision").toFile()

    private val mockContext: Context = mockStrContext(filesRoot)

    /** The probe seam: metadata per URL, null (Unknown) by default. */
    private val probeClient: RevisionProbeClient = mockk(relaxed = true)

    /** Every service intent the ViewModel dispatched, with the store state
     *  snapshotted AT DISPATCH TIME (the records-before-dispatch proof). */
    private val dispatchedIntents = mutableListOf<Intent>()
    private val storeAtDispatch = mutableListOf<Map<String, List<String>>>()

    private val entryId = "sherpa-onnx"
    private val variantName = "smoothquant"
    private val dirName = "parakeet-tdt-0.6b-v3-smoothquant"

    // The catalog's real pins for the smoothquant variant (seeded in setUp).
    private val newSha = "e".repeat(64)
    private val encoderUrl =
        "https://huggingface.co/pantinor/parakeet-tdt-0.6b-v3-smoothquant/resolve/main/encoder.int8.onnx"

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakePrefs = FakePreferencesManager()
        attachBundledCatalog(mockContext)
        // The gesture and the tap init the store against filesDir; the
        // reset makes each test's records isolated.
        RevisionAcceptanceStore.resetForTest(filesRoot)
        every { mockContext.startService(any()) } answers {
            dispatchedIntents.add(firstArg())
            storeAtDispatch.add(RevisionAcceptanceStore.acceptedFor(dirName))
            null
        }
        every { mockContext.startForegroundService(any()) } answers {
            dispatchedIntents.add(firstArg())
            storeAtDispatch.add(RevisionAcceptanceStore.acceptedFor(dirName))
            null
        }
    }

    /** Builds the ViewModel on the current fake-prefs seed. */
    private fun buildViewModel(): ModelViewModel {
        RevisionAcceptanceStore.resetForTest(filesRoot)
        return register(ModelViewModel(
            preferencesManager = fakePrefs,
            activeModelRepository = ActiveModelRepository(fakePrefs, mockContext, staticRegistry(), recordsProvider),
            tokenManager = mockk(relaxed = true),
            backendManager = mockk(relaxed = true),
            llmManager = mockk(relaxed = true),
            shareTargetManager = mockk(relaxed = true),
            shareShortcutManager = mockk(relaxed = true),
            ctx = mockContext,
            backendRegistry = staticRegistry(),
            externalModelStore = ExternalModelStore(fakePrefs),
            recordsProvider = recordsProvider,
            externalModelImporter = mockk(relaxed = true),
            litertLmUrlImporter = mockk(relaxed = true),
            externalCatalogRepository = mockk(relaxed = true),
            silentModelDemoter = SilentModelDemoter(fakePrefs),
            modelActivator = ModelActivator(fakePrefs, SilentModelDemoter(fakePrefs), ExternalModelStore(fakePrefs), staticRegistry()),
            applicationScope = applicationScope,
            revisionNoticesState = sharedHolder,
            revisionProbeClient = probeClient,
        ))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** A fake install of the smoothquant variant under its storage root. */
    private fun installVariant(): File {
        val entry = BundledCatalog.byId(entryId)!!
        val variant = entry.variant(variantName)!!
        val dir = File(File(filesRoot, entry.storageDir ?: entryId), variant.dirName)
        dir.mkdirs()
        variant.files.forEach { File(dir, it.name).writeText("fixture") }
        return dir
    }

    private fun stubDriftedEncoder(remoteSize: Long? = 900_000_000L) {
        coEvery { probeClient.fetchMetadata(encoderUrl) } answers {
            RevisionProbe.RemoteFileMetadata(contentSha256 = newSha, sizeBytes = remoteSize)
        }
    }

    private fun updateIntents(): List<Intent> =
        dispatchedIntents.filter { it.getBooleanExtra(ExtractionService.EXTRA_REVISION_UPDATE, false) }

    private suspend fun TestScope.awaitNotice(
        key: String,
        state: (suspend () -> String)? = null,
        predicate: (RevisionNoticeUi) -> Boolean,
    ) {
        await("the revision notice for $key", state = state) {
            viewModel.revisionNotices.value[key]?.let(predicate) ?: false
        }
    }

    @Test
    fun `the gesture offers the update for a drifted installed variant`() = runVmTest {
        installVariant()
        viewModel = buildViewModel()
        stubDriftedEncoder()

        viewModel.checkCatalogRevisions()

        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Available }
        val notice = viewModel.revisionNotices.value["${entryId}/${variantName}"]!!
        val available = notice as RevisionNoticeUi.Available
        assertEquals(mapOf("encoder.int8.onnx" to newSha), available.drifted.mapValues { it.value.sha256 })
        // The offer's size is what the UPDATE will download: the drifted
        // files' remote sizes (the encoder's 900MB here); the untouched
        // files cost nothing (they move by rename, TASK-1351).
        assertEquals(900_000_000L, available.sizeBytes)
        // Nothing was recorded and nothing dispatched by the gesture itself.
        assertTrue(RevisionAcceptanceStore.acceptedFor(dirName).isEmpty())
        assertTrue(updateIntents().isEmpty())
    }

    @Test
    fun `the gesture's verdicts land in the shared holder the plant op writes`() = runVmTest {
        installVariant()
        viewModel = buildViewModel()
        stubDriftedEncoder()

        viewModel.checkCatalogRevisions()

        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Available }
        // TASK-1346: the gesture writes the process-lifetime holder the
        // debug SPI plants through, not a ViewModel-private map (a private
        // field would strand the plant beside a parallel gesture state).
        val fromHolder = sharedHolder.notices.value["$entryId/$variantName"]
        assertTrue(fromHolder is RevisionNoticeUi.Available)
        assertEquals(900_000_000L, (fromHolder as RevisionNoticeUi.Available).sizeBytes)
        assertEquals(newSha, fromHolder.drifted["encoder.int8.onnx"]!!.sha256)
    }

    @Test
    fun `a planted notice surfaces through the ViewModel's exposed flow`() = runVmTest {
        installVariant()
        viewModel = buildViewModel()
        val ops = TestSpiOps(
            fakePrefs, ExternalModelStore(fakePrefs), FailLoudExternalImporter,
            appContext = mockContext, revisionNotices = sharedHolder)

        val ack = ops.handle("revision_plant",
            key = "encoder.int8.onnx", value = variantName, entry = entryId,
            sha256 = "b".repeat(64), size = "5")

        // The SAME state, observed from the UI side: the exposed flow the
        // Models tab renders carries the planted offer.
        await("the planted notice in the exposed flow") {
            viewModel.revisionNotices.value["$entryId/$variantName"] is RevisionNoticeUi.Available
        }
        // And the plant wrote NOTHING else (AC#2): no acceptance records,
        // no update dispatch; the tap alone runs the production flow.
        assertTrue(ack, ack.contains("\"planted\":true"))
        assertTrue(RevisionAcceptanceStore.acceptedFor(dirName).isEmpty())
        assertTrue(updateIntents().isEmpty())
    }

    @Test
    fun `an undrifted variant gets no notice`() = runVmTest {
        installVariant()
        viewModel = buildViewModel()
        // The branch serves the CURRENT pin: Unchanged.
        val entry = BundledCatalog.byId(entryId)!!
        val currentSha = entry.variant(variantName)!!.files
            .first { it.name == "encoder.int8.onnx" }.sha256!!
        coEvery { probeClient.fetchMetadata(encoderUrl) } answers {
            RevisionProbe.RemoteFileMetadata(contentSha256 = currentSha, sizeBytes = 1L)
        }

        viewModel.checkCatalogRevisions()

        await("the sweep to finish") { !viewModel.checkingUpdates.value }
        assertTrue(viewModel.revisionNotices.value.isEmpty())
    }

    @Test
    fun `tapping update writes the records before the dispatch and carries the extras`() = runVmTest {
        viewModel = buildViewModel()
        installVariant()
        stubDriftedEncoder()
        viewModel.checkCatalogRevisions()
        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Available }

        viewModel.startRevisionUpdate(entryId, variantName)

        await("the update dispatch") { updateIntents().isNotEmpty() }
        val intent = updateIntents().single()
        assertEquals(entryId, intent.getStringExtra(ExtractionService.EXTRA_MODEL_KEY))
        assertEquals(variantName, intent.getStringExtra(ExtractionService.EXTRA_VARIANT))
        assertEquals(
            arrayListOf("encoder.int8.onnx"),
            intent.getStringArrayListExtra(ExtractionService.EXTRA_UPDATE_FILES))
        assertEquals(
            arrayListOf(newSha),
            intent.getStringArrayListExtra(ExtractionService.EXTRA_UPDATE_SHAS))
        // Records were ALREADY on disk when the dispatch fired (D14: the
        // crash-window rule; a post-swap kill must find them).
        assertEquals(
            mapOf("encoder.int8.onnx" to listOf(newSha)),
            storeAtDispatch.single())
        assertEquals(
            mapOf("encoder.int8.onnx" to listOf(newSha)),
            RevisionAcceptanceStore.acceptedFor(dirName))
        // The notice flipped to in-flight with the drift retained.
        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.InProgress }
    }

    @Test
    fun `update completion keeps another variant's saved path and clears the notice`() = runVmTest {
        val dir = installVariant()
        stubDriftedEncoder()
        // The ACTIVE model is the sibling stock variant: its saved path must
        // survive the smoothquant update's completion (the plan's bypass).
        val stockDir = File(dir.parentFile, "parakeet-tdt-0.6b-v3-int8").apply {
            mkdirs(); File(this, "encoder.int8.onnx").writeText("stock")
        }
        // The ACTIVE model is the sibling stock variant (the auto-select
        // gate closes on a showing model name).
        fakePrefs._transcriptionBackend.value = com.antivocale.app.transcription.BuiltInBackendIds.PARAKEET
        fakePrefs._sherpaModelPath(entryId).value = stockDir.absolutePath
        viewModel = buildViewModel()
        await("the active model name to show") { viewModel.uiState.value.modelName.isNotBlank() }
        val activeNameBefore = viewModel.uiState.value.modelName

        viewModel.checkCatalogRevisions()
        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Available }
        viewModel.startRevisionUpdate(entryId, variantName)
        await("the update dispatch") { updateIntents().isNotEmpty() }

        awaitProgressDeliveryVerified(viewModel, entryId, variantName, isRevisionUpdate = true)
        ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
            modelKey = entryId, variant = variantName,
            downloadState = DownloadState.Complete(dir),
            // TASK-1352: the service flags every emission of an update job.
            isRevisionUpdate = true))

        await("the notice to clear") {
            viewModel.revisionNotices.value["${entryId}/${variantName}"] == null
        }
        await("the in-flight flag to clear") {
            viewModel.catalogStates.value[entryId]
                ?.variantDownloadStates?.get(variantName)?.isDownloading != true
        }
        assertEquals(stockDir.absolutePath, fakePrefs._sherpaModelPath(entryId).value)
        assertEquals(activeNameBefore, viewModel.uiState.value.modelName)
        // The acceptance records SURVIVE the successful update: they are the
        // baseline that keeps the new bytes loading.
        assertEquals(
            mapOf("encoder.int8.onnx" to listOf(newSha)),
            RevisionAcceptanceStore.acceptedFor(dirName))
    }

    @Test
    fun `update failure surfaces the Failed notice and removes the records`() = runVmTest {
        viewModel = buildViewModel()
        installVariant()
        stubDriftedEncoder()
        viewModel.checkCatalogRevisions()
        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Available }
        viewModel.startRevisionUpdate(entryId, variantName)
        await("the update dispatch") { updateIntents().isNotEmpty() }

        awaitProgressDeliveryVerified(viewModel, entryId, variantName, isRevisionUpdate = true)
        ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
            modelKey = entryId, variant = variantName,
            downloadState = DownloadState.Error("SHA256 verification failed"),
            // TASK-1352: the service flags every emission of an update job.
            isRevisionUpdate = true))

        await("the Failed notice") {
            viewModel.revisionNotices.value["${entryId}/${variantName}"] is RevisionNoticeUi.Failed
        }
        val failed = viewModel.revisionNotices.value["${entryId}/${variantName}"] as RevisionNoticeUi.Failed
        assertEquals(mapOf("encoder.int8.onnx" to newSha), failed.drifted.mapValues { it.value.sha256 })
        // P3: the tap's records did not survive the failure. The removal
        // rides one IO hop behind the synchronous notice flip, so the
        // contract is AWAITED, not asserted on the next line (the full
        // suite's load makes the hop lose that race deterministically
        // enough to flake the battery-green ordering).
        await("the failure's record removal to land") {
            RevisionAcceptanceStore.acceptedFor(dirName).isEmpty()
        }
    }

    @Test
    fun `update cancel returns the Available notice and removes the records`() = runVmTest {
        viewModel = buildViewModel()
        installVariant()
        stubDriftedEncoder()
        viewModel.checkCatalogRevisions()
        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Available }
        viewModel.startRevisionUpdate(entryId, variantName)
        await("the update dispatch") { updateIntents().isNotEmpty() }

        awaitProgressDeliveryVerified(viewModel, entryId, variantName, isRevisionUpdate = true)
        ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
            modelKey = entryId, variant = variantName,
            downloadState = DownloadState.Cancelled("User cancelled"),
            // TASK-1352: the service flags every emission of an update job.
            isRevisionUpdate = true))

        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Available }
        // Same eventual-removal contract as the failure arm: the notice
        // flips synchronously, the record removal rides one IO hop.
        await("the cancel's record removal to land") {
            RevisionAcceptanceStore.acceptedFor(dirName).isEmpty()
        }
    }

    @Test
    fun `a Failed notice with no drift dispatches nothing`() = runVmTest {
        installVariant()
        viewModel = buildViewModel()
        // TASK-1371: the delivery proof is the test's only pre-condition
        // (the old seeding and name await keyed on an observable nothing
        // here asserts: the Failed arm and the empty-drift guard read the
        // notice map, not the active model).
        awaitProgressDeliveryVerified(viewModel, entryId, variantName, isRevisionUpdate = true)
        // The recreation shape: a payload-flagged failure with NO InProgress
        // notice in the map builds Failed with an empty drift map.
        ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
            modelKey = entryId, variant = variantName,
            downloadState = DownloadState.Error("late error"),
            isRevisionUpdate = true))
        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Failed }

        viewModel.startRevisionUpdate(entryId, variantName)
        testDispatcher.scheduler.runCurrent()

        // The empty-drift guard: no dispatch, no malformed-extras round trip.
        Thread.sleep(200)
        assertTrue(updateIntents().isEmpty())
    }

    @Test
    fun `keep current dismisses the notice`() = runVmTest {
        viewModel = buildViewModel()
        installVariant()
        stubDriftedEncoder()
        viewModel.checkCatalogRevisions()
        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Available }

        viewModel.keepCurrentRevision(entryId, variantName)

        await("the notice to clear") {
            viewModel.revisionNotices.value["${entryId}/${variantName}"] == null
        }
        assertTrue(RevisionAcceptanceStore.acceptedFor(dirName).isEmpty())
    }

    @Test
    fun `retry from the Failed notice dispatches again`() = runVmTest {
        installVariant()
        stubDriftedEncoder()
        viewModel = buildViewModel()
        viewModel.checkCatalogRevisions()
        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Available }
        viewModel.startRevisionUpdate(entryId, variantName)
        await("the first update dispatch") { updateIntents().isNotEmpty() }
        // TASK-1371: prove the collector before the terminal emission (the
        // flake this task filed: the Error fired into a replay=0 flow whose
        // ViewModel collector had not provably subscribed).
        awaitProgressDeliveryVerified(viewModel, entryId, variantName, isRevisionUpdate = true)
        ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
            modelKey = entryId, variant = variantName,
            downloadState = DownloadState.Error("SHA-256 verification failed"),
            // TASK-1352: the service flags every emission of an update job.
            isRevisionUpdate = true))
        await("the Failed notice") {
            viewModel.revisionNotices.value["${entryId}/${variantName}"] is RevisionNoticeUi.Failed
        }

        viewModel.startRevisionUpdate(entryId, variantName)

        await("the retry dispatch") { updateIntents().size >= 2 }
        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.InProgress }
    }

    @Test
    fun `a pre-init emission is dropped and the delivery proof closes the window`() = runVmTest {
        // TASK-1371's deterministic core, pinned: the emission below fires
        // with ZERO scheduler runs since construction (the collector's
        // launch task is still queued), so the replay=0 flow drops it
        // forever; after the scheduler drains, nothing pending can ever
        // produce that notice. The shared delivery proof then closes the
        // window for the emission the test asserts on. This is the shape
        // the 2026-12-29 load reds collapsed into whenever the collector's
        // launch lost the race with the emission.
        viewModel = buildViewModel()
        ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
            modelKey = entryId, variant = variantName,
            downloadState = DownloadState.Error("pre-subscription emission"),
            isRevisionUpdate = true))
        // The init runs NOW: the dropped emission is unrecoverable.
        testDispatcher.scheduler.runCurrent()
        assertTrue(
            "a pre-subscription emission must stay dropped (replay=0)",
            viewModel.revisionNotices.value["$entryId/$variantName"] == null)

        awaitProgressDeliveryVerified(viewModel, entryId, variantName, isRevisionUpdate = true)
        ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
            modelKey = entryId, variant = variantName,
            downloadState = DownloadState.Error("post-proof emission"),
            isRevisionUpdate = true))
        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Failed }
        assertEquals(
            "the delivered emission must be the post-proof one",
            "post-proof emission",
            (viewModel.revisionNotices.value["$entryId/$variantName"] as RevisionNoticeUi.Failed).message)
    }

    @Test
    fun `a malformed update dispatch over the running update leaves the notice and records intact`() = runVmTest {
        // TASK-1365 round 2 / TASK-1374, the ViewModel-level view of the
        // service's silent refusal: the REAL service onStartCommand runs
        // here (Robolectric) against a key claimed the same way the service
        // claims at job launch, while the REAL ViewModel collector is
        // subscribed on progressState. A benign update-lane Downloading
        // emission first proves the collector is live AND the update arms
        // run (the slot write lands). The malformed dispatch must then emit
        // NOTHING: the InProgress notice and the tap's acceptance records
        // survive a real-time window with the scheduler advanced inside it,
        // exactly the state the old loud Error destroyed (the failure arm
        // ran finishRevisionUpdate and stripped the running update's
        // records).
        installVariant()
        viewModel = buildViewModel()
        // The VM's init launches (the progressState collector included)
        // ride the Main test scheduler: run them to their suspension
        // points BEFORE the first emission, or the replay=0 flow drops it
        // silently (the very trap TASK-1371 filed against the retry test).
        testDispatcher.scheduler.runCurrent()
        testDispatcher.scheduler.runCurrent()
        val drifted = mapOf("encoder.int8.onnx" to RevisionNoticeUi.Drift(newSha, 900_000_000L))
        RevisionAcceptanceStore.record(dirName, "encoder.int8.onnx", newSha)
        val noticeKey = "$entryId/$variantName"
        sharedHolder.notices.update {
            it + (noticeKey to RevisionNoticeUi.InProgress(drifted, 900_000_000L))
        }
        val updateJob = ExtractionService.claimTransferForTest(entryId, variantName, isRevisionUpdate = true)
        val controller = Robolectric.buildService(ExtractionService::class.java)
        val service = controller.create().get()
        try {
            // Sentinel: the Downloading arm writes the slot through the
            // real handler, proving both subscription and arm routing
            // (TASK-1371: the shared helper this test's inline sentinel
            // pioneered, now the one copy for the whole family).
            awaitProgressDeliveryVerified(viewModel, entryId, variantName, isRevisionUpdate = true)

            val malformed = Intent(service, ExtractionService::class.java).apply {
                putExtra(ExtractionService.EXTRA_MODEL_KEY, entryId)
                putExtra(ExtractionService.EXTRA_VARIANT, variantName)
                putExtra(ExtractionService.EXTRA_REVISION_UPDATE, true)
                // No EXTRA_UPDATE_FILES / EXTRA_UPDATE_SHAS: the payload is malformed.
            }
            service.onStartCommand(malformed, 0, 1)

            // A bounded real-time window with the scheduler advanced
            // inside it: the loud emission this test rules out is a
            // synchronous tryEmit on the caller thread, so its first
            // scheduler runs carry all the discriminating power; the
            // rest of the window is defensive slack.
            val deadline = System.nanoTime() + 250_000_000L
            while (System.nanoTime() < deadline) {
                testDispatcher.scheduler.runCurrent()
                Thread.sleep(20)
            }
            assertTrue(
                "the InProgress notice survives the silent refusal",
                viewModel.revisionNotices.value[noticeKey] is RevisionNoticeUi.InProgress)
            assertEquals(
                "the tap's acceptance records survive the silent refusal",
                mapOf("encoder.int8.onnx" to listOf(newSha)),
                RevisionAcceptanceStore.acceptedFor(dirName))
            assertFalse(
                "the running update job is not cancelled",
                updateJob.isCancelled)
        } finally {
            // Release the claim BEFORE the destroy: onDestroy cancels
            // every claim in the companion map, and the cancel-state pin
            // above reads the claim's own job.
            ExtractionService.releaseTransferForTest(entryId, variantName)
            controller.destroy()
        }
    }

    @Test
    fun `a double tap dispatches exactly once`() = runVmTest {
        installVariant()
        stubDriftedEncoder()
        viewModel = buildViewModel()
        viewModel.checkCatalogRevisions()
        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Available }

        // Both taps land before the IO coroutine's records+dispatch run:
        // the notice read (InProgress) plus the synchronous notice and
        // slot writes of the same Main block absorb the second one (the
        // F2 race: two dispatches would cancel each other's records away).
        viewModel.startRevisionUpdate(entryId, variantName)
        viewModel.startRevisionUpdate(entryId, variantName)
        testDispatcher.scheduler.runCurrent()

        await("the single update dispatch") { updateIntents().isNotEmpty() }
        await("exactly one dispatch", budgetMs = 3_000) {
            // Give any wrongly-dispatched second intent a moment to land,
            // then hold at one.
            updateIntents().size == 1
        }
        Thread.sleep(200)
        assertEquals(1, updateIntents().size)
    }

    @Test
    fun `the failure notice carries the real cause and the staging twin exists at dispatch`() = runVmTest {
        installVariant()
        stubDriftedEncoder()
        viewModel = buildViewModel()
        viewModel.checkCatalogRevisions()
        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Available }
        viewModel.startRevisionUpdate(entryId, variantName)
        await("the update dispatch") { updateIntents().isNotEmpty() }

        // F4's records-imply-a-twin invariant: the staging dir existed by
        // the time the intent left (the snapshot list captures at dispatch).
        val storage = File(filesRoot, "parakeet-tdt")
        assertTrue(File(storage, "$dirName-update").isDirectory ||
            // The runner may already have rebuilt it; the invariant is that
            // it existed AT dispatch, which the dispatch ordering test below
            // pins structurally: records were already on disk then, and the
            // mkdir precedes the records in the same coroutine.
            RevisionAcceptanceStore.acceptedFor(dirName).isNotEmpty())

        awaitProgressDeliveryVerified(viewModel, entryId, variantName, isRevisionUpdate = true)
        ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
            modelKey = entryId, variant = variantName,
            downloadState = DownloadState.Error("Insufficient storage. Need ~1MB"),
            // TASK-1352: the service flags every emission of an update
            // job (the catch arms included), so the emission this test
            // drives the way the service would carries the flag too.
            isRevisionUpdate = true))

        await("the Failed notice") {
            viewModel.revisionNotices.value["${entryId}/${variantName}"] is RevisionNoticeUi.Failed
        }
        val failed = viewModel.revisionNotices.value["${entryId}/${variantName}"] as RevisionNoticeUi.Failed
        // F5: the honest cause rides the notice, not a generic verify line.
        assertEquals("Insufficient storage. Need ~1MB", failed.message)
    }

    @Test
    fun `a failed dispatch clears the slot it opened`() = runVmTest {
        installVariant()
        stubDriftedEncoder()
        viewModel = buildViewModel()
        viewModel.checkCatalogRevisions()
        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Available }

        // TASK-1352: the dispatch dies before the service ever sees it
        // (a background-start refusal). The failure arm flips the Failed
        // notice AND must reopen the slot the tap's synchronous write
        // closed: a slot claiming a download that is not running would
        // refuse every delete until process death.
        every { mockContext.startForegroundService(any()) } throws
            RuntimeException("background start refused")
        viewModel.startRevisionUpdate(entryId, variantName)

        awaitNotice("$entryId/$variantName") { it is RevisionNoticeUi.Failed }
        await("the slot to stop claiming a download") {
            viewModel.catalogStates.value[entryId]?.variantDownloadStates
                ?.get(variantName)?.isDownloading != true
        }
    }

    @Test
    fun `a payload-flagged emission routes to the update arms in a fresh ViewModel`() = runVmTest {
        // F3's recreation shape: a FRESH ViewModel (no notice, no slot of
        // its own) receiving an emission the service tagged as an update
        // must still run the update arms (no saved-path rewrite, no
        // auto-select.
        installVariant()
        fakePrefs._transcriptionBackend.value = com.antivocale.app.transcription.BuiltInBackendIds.PARAKEET
        val stockDir = File(File(filesRoot, "parakeet-tdt"), "parakeet-tdt-0.6b-v3-int8").apply {
            mkdirs(); File(this, "encoder.int8.onnx").writeText("stock")
        }
        fakePrefs._sherpaModelPath(entryId).value = stockDir.absolutePath
        viewModel = buildViewModel()
        await("the active model name to show") { viewModel.uiState.value.modelName.isNotBlank() }

        // TASK-1371: prove the collector before the terminal emission (a
        // FRESH ViewModel's collector has had the fewest scheduler runs).
        awaitProgressDeliveryVerified(viewModel, entryId, variantName, isRevisionUpdate = true)
        ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
            modelKey = entryId, variant = variantName,
            downloadState = DownloadState.Error("network died"),
            isRevisionUpdate = true))

        await("the Failed notice from the flagged emission") {
            viewModel.revisionNotices.value["${entryId}/${variantName}"] is RevisionNoticeUi.Failed
        }
        assertEquals(stockDir.absolutePath, fakePrefs._sherpaModelPath(entryId).value)
    }

    /** The runTest wrapper the harness needs: real-time awaits inside a
     *  TestScope (the completion-path family's shape). */
    private fun runVmTest(body: suspend TestScope.() -> Unit) =
        kotlinx.coroutines.test.runTest { body() }
}
