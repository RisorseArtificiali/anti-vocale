package com.antivocale.app.ui.viewmodel

import android.content.Context
import com.antivocale.app.R
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelSource
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.LinkedCatalogRef
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.download.DownloadState
import com.antivocale.app.data.download.RevisionAcceptanceStore
import com.antivocale.app.data.download.RevisionProbe
import com.antivocale.app.data.download.RevisionProbeClient
import com.antivocale.app.data.download.UpdateDirNames
import com.antivocale.app.service.ExtractionService
import com.antivocale.app.testing.DialogSpiBridge
import com.antivocale.app.testing.FailLoudExternalImporter
import com.antivocale.app.testing.attachBundledCatalog
import com.antivocale.app.testing.await
import com.antivocale.app.testing.mockStrContext
import com.antivocale.app.transcription.ModelDirIntegrity
import com.antivocale.app.transcription.ModelActivator
import com.antivocale.app.transcription.SilentModelDemoter
import com.antivocale.app.transcription.staticRegistry
import com.antivocale.app.ui.components.RevisionNoticeUi
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * TASK-1345: the delete lane's transfer guard. A delete confirmed while
 * the variant is downloading or its revision update is running must be
 * refused before any file is touched, on every entry point (the card
 * dialog, a lingering dialog, the debug SPI's dialog confirm), and a
 * deleted variant must leave no acceptance records behind.
 *
 * The swap-window test materializes the two-rename window by hand (live
 * renamed to its -old twin, staging not yet renamed in), which is the
 * exact state [com.antivocale.app.data.download.RevisionUpdateRunner.swap]
 * produces between its two renames: the unguarded delete answers TRUE on
 * the absent live dir (SherpaOnnxModelDownloader's dir-gone
 * postcondition), strips the state and clears the saved path, and the
 * staging rename plus the Complete emission resurrect the variant with
 * the acceptance rows intact.
 *
 * Snackbar texts render as "str:<resId>:<args>" through the house
 * mockStrContext, so the refusal/acceptance discriminators key on the
 * resource ids, not the English copy.
 *
 * TASK-1352 adds the two recreation shapes the service-side owner must
 * cover: a ViewModel REBUILT mid-update (its first gesture sweep must
 * keep the InProgress notice and the running card, and the delete stays
 * refused), and a transfer the ViewModel NEVER started (the SPI dispatch
 * of the 2026-12-29 device finding: the service-side claim is the only
 * signal, claimed through the companion's test seam).
 *
 * HARNESS TRAP (the full-suite reds of 2026-12-29, five reproductions):
 * both flows this class drives are replay=0 SharedFlows, which DROP an
 * emission fired before any subscriber exists; the drop is silent and
 * permanent. In the
 * full flavor suite the harness cannot assume WHEN its collectors
 * subscribe: the snackbar collector rides Dispatchers.Default (a real
 * worker must first run the launch), and the ViewModel's own
 * ExtractionService.progressState collector rides the Main test scheduler
 * (its launch task provably ran late under suite load: an independent
 * probe subscriber with the same launch shape missed the same emission,
 * and both subscribers were delivering moments later). So the class PROVES
 * subscription before relying on it: [buildWithCollector] blocks on an
 * onSubscription latch, and every terminal emission the tests assert on is
 * preceded by a benign progress emission whose delivery the test awaits
 * ([awaitProgressDeliveryVerified]). In a quiet targeted battery none of
 * this is observable; under fork load it is the difference between green
 * and a 30s timeout with an empty evidence list.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@org.junit.runner.RunWith(androidx.test.ext.junit.runners.AndroidJUnit4::class)
class ModelViewModelDeleteDuringTransferTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()

    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private val recordsProvider = FakeExternalRecordsProvider()
    private val sharedHolder = RevisionNoticesState()
    private lateinit var fakePrefs: FakePreferencesManager
    private lateinit var viewModel: ModelViewModel

    private val filesRoot = Files.createTempDirectory("mvm-delguard").toFile()

    private val mockContext: Context = mockStrContext(filesRoot)

    private val probeClient: RevisionProbeClient = mockk(relaxed = true)

    private val entryId = "sherpa-onnx"
    private val variantName = "smoothquant"
    private val dirName = "parakeet-tdt-0.6b-v3-smoothquant"

    private val newSha = "e".repeat(64)
    private val encoderUrl =
        "https://huggingface.co/pantinor/parakeet-tdt-0.6b-v3-smoothquant/resolve/main/encoder.int8.onnx"

    /** The scope the snackbar collector runs on (cancelled by the
     *  ordered teardown). A REAL dispatcher: the awaited emitters in this
     *  class are cross-thread IO coroutines, not scheduler-ordered; see
     *  the class KDoc, HARNESS TRAP. */
    private val snackbarScope = register(CoroutineScope(SupervisorJob() + Dispatchers.Default))

    /** Counts down when the snackbar collector is actually subscribed
     *  ([onSubscription] fires at subscription time). Re-armed by every
     *  [buildWithCollector]: the recreation tests build a SECOND
     *  ViewModel and must prove ITS collector too. */
    private var snackbarSubscribed = CountDownLatch(1)

    /** The snackbar texts seen so far (str:<resId>:<args> renders),
     *  concurrent because the collector thread appends while the test
     *  thread reads inside awaits. */
    private val snackbars = java.util.concurrent.CopyOnWriteArrayList<ModelViewModel.SnackbarEvent.Message>()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fakePrefs = FakePreferencesManager()
        attachBundledCatalog(mockContext)
        RevisionAcceptanceStore.resetForTest(filesRoot)
        every { mockContext.startService(any()) } returns null
        every { mockContext.startForegroundService(any()) } returns null
    }

    @After
    fun tearDown() {
        // The bridge handles this suite drives must not leak into the
        // next class wired to dead ViewModels (the reset the two
        // SPI-driving siblings run; onCleared never fires in tests), and
        // the service-side transfer map is process-global the same way.
        DialogSpiBridge.resetForTest()
        ExtractionService.resetTransfersForTest()
        Dispatchers.resetMain()
    }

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

    /** Builds the ViewModel, starts collecting its snackbars, and awaits
     *  PROOF of that subscription (the class KDoc's HARNESS TRAP; the
     *  shared await carries the load-hardened budget and diagnostics). */
    private suspend fun TestScope.buildWithCollector() {
        snackbarSubscribed = CountDownLatch(1)
        viewModel = buildViewModel()
        snackbarScope.launch {
            viewModel.snackbarEvent
                .onSubscription { snackbarSubscribed.countDown() }
                .collect { if (it is ModelViewModel.SnackbarEvent.Message) snackbars.add(it) }
        }
        await("the snackbar collector to subscribe") { snackbarSubscribed.count == 0L }
    }

    private fun installVariant(): File {
        val entry = BundledCatalog.byId(entryId)!!
        val variant = entry.variant(variantName)!!
        val dir = File(File(filesRoot, entry.storageDir ?: entryId), variant.dirName)
        dir.mkdirs()
        variant.files.forEach { File(dir, it.name).writeText("fixture") }
        return dir
    }

    private fun stubDriftedEncoder() {
        coEvery { probeClient.fetchMetadata(encoderUrl) } answers {
            RevisionProbe.RemoteFileMetadata(contentSha256 = newSha, sizeBytes = 900_000_000L)
        }
    }

    private fun refusalText(): String = "str:${R.string.model_delete_transfer_active}"
    private fun deletedTextPrefix(): String = "str:${R.string.catalog_model_deleted}:"

    /** Waits until the delete confirm answered with EITHER snackbar. */
    private suspend fun TestScope.awaitDeleteVerdict(what: String) {
        await(what, state = { "snackbars=$snackbars" }) {
            snackbars.any { it.text.startsWith(refusalText()) || it.text.startsWith(deletedTextPrefix()) }
        }
    }

    /** The benign percent the next [awaitProgressDeliveryVerified] call
     *  emits and awaits (both lanes write progressPercent / 100f). Each
     *  call takes a FRESH value: a stale slot from an earlier probe (the
     *  Cancelled arm preserves downloadProgress) must never satisfy a
     *  later proof. */
    private var nextDeliveryProbePercent = 37f

    /** PROOF the ViewModel's ExtractionService.progressState collector is
     *  subscribed and delivering: a benign mid-download progress awaited
     *  until the slot reflects it, issued before every terminal emission a
     *  test asserts on (the class KDoc's HARNESS TRAP; both the fresh and
     *  the revision-update lane write downloadProgress, and no flag the
     *  tests pin is touched). */
    /** [isRevisionUpdate] routes the probe through the same lane the
     *  following terminal emission will take (the recreation tests drive
     *  the update lane). The probe RETRIES with a fresh percent: the
     *  flow is replay=0, so a probe fired before the ViewModel's
     *  collector subscribed is lost forever (observed once as a first-
     *  proof timeout in the 2026-12-29 red-unwind run); a fresh percent
     *  per attempt means a stale slot can never satisfy a retry. */
    private suspend fun TestScope.awaitProgressDeliveryVerified(
        isRevisionUpdate: Boolean = false,
    ) {
        var lastError: AssertionError? = null
        for (attempt in 1..3) {
            val percent = nextDeliveryProbePercent++
            ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
                modelKey = entryId, variant = variantName,
                downloadState = DownloadState.Downloading(
                    bytesDownloaded = 370, totalBytes = 1000,
                    progressPercent = percent),
                isRevisionUpdate = isRevisionUpdate))
            try {
                await("the progress collector to prove delivery (attempt $attempt)", budgetMs = 5_000) {
                    (viewModel.catalogStates.value[entryId]
                        ?.variantDownloadStates?.get(variantName)?.downloadProgress ?: 0f) >=
                        percent / 100f
                }
                return
            } catch (e: AssertionError) {
                lastError = e
            }
        }
        throw lastError!!
    }

    private suspend fun TestScope.awaitPresence() {
        await("the variant's card presence to derive from disk") {
            viewModel.catalogStates.value[entryId]?.downloadedVariants?.contains(variantName) == true
        }
    }

    private fun runVmTest(body: suspend TestScope.() -> Unit) =
        runTest { body() }

    @Test
    fun `a delete landing between the swap renames is refused and the variant lands present with its records`() =
        runVmTest {
            val dir = installVariant()
            stubDriftedEncoder()
            // The deleted variant would also be the SAVED one: the
            // unguarded mid-swap delete clears the saved preference.
            fakePrefs._sherpaModelPath(entryId).value = dir.absolutePath
            buildWithCollector()
            awaitPresence()
            val key = "$entryId/$variantName"
            // The delete dialog lingers from before the update started.
            viewModel.showDeleteDialog(entryId, variantName)

            viewModel.checkCatalogRevisions()
            await("the update offer") { viewModel.revisionNotices.value[key] is RevisionNoticeUi.Available }
            viewModel.startRevisionUpdate(entryId, variantName)
            await("the in-flight notice") { viewModel.revisionNotices.value[key] is RevisionNoticeUi.InProgress }

            // The swap window: rename 1 done (live -> old), rename 2
            // (staging -> live) still pending.
            val oldTwin = File(dir.parentFile, UpdateDirNames.oldName(dirName))
            val staging = File(dir.parentFile, UpdateDirNames.stagingName(dirName))
            assertTrue(dir.renameTo(oldTwin))
            staging.mkdirs()
            File(staging, "encoder.int8.onnx").writeText("new revision bytes")

            viewModel.confirmDelete(entryId)

            awaitDeleteVerdict("the mid-swap delete confirm to answer")
            assertTrue("the refusal must surface, got: $snackbars",
                snackbars.any { it.text.startsWith(refusalText()) })
            assertTrue("no deleted snackbar may fire mid-swap, got: $snackbars",
                snackbars.none { it.text.startsWith(deletedTextPrefix()) })
            // No file touched: both twins exactly as the window left them.
            assertTrue("the old twin must survive the refused delete", oldTwin.isDirectory)
            assertTrue("the staging twin must survive the refused delete", staging.isDirectory)
            assertEquals("the saved path must survive the refused delete",
                dir.absolutePath, fakePrefs._sherpaModelPath(entryId).value)
            assertTrue("the card must keep the variant",
                viewModel.catalogStates.value[entryId]?.downloadedVariants?.contains(variantName) == true)

            // Rename 2 lands, the service cleans the old twin and emits
            // the completion the ViewModel's update arm consumes. Delivery
            // proof first (both lanes write downloadProgress, which is
            // what the probe proves, whichever lane routes it).
            assertTrue(staging.renameTo(dir))
            oldTwin.deleteRecursively()
            awaitProgressDeliveryVerified()
            ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
                modelKey = entryId, variant = variantName,
                downloadState = DownloadState.Complete(dir), isRevisionUpdate = true))

            await("the notice to clear") { viewModel.revisionNotices.value[key] == null }
            await("the download slot to close") {
                viewModel.catalogStates.value[entryId]
                    ?.variantDownloadStates?.get(variantName)?.isDownloading != true
            }
            // Terminal invariant: fully PRESENT with its records (the
            // delete was refused), never half-resurrected. The rows are
            // persisted by startRevisionUpdate's IO coroutine, which can
            // still be in flight when the In-progress notice await
            // returned: await them, never race them.
            await("the acceptance rows to land the tap's") {
                RevisionAcceptanceStore.acceptedFor(dirName) ==
                    mapOf("encoder.int8.onnx" to listOf(newSha))
            }
            assertTrue("the variant must land present after the update",
                viewModel.catalogStates.value[entryId]?.downloadedVariants?.contains(variantName) == true)
            assertEquals("the acceptance rows must be exactly the tap's",
                mapOf("encoder.int8.onnx" to listOf(newSha)),
                RevisionAcceptanceStore.acceptedFor(dirName))
            assertEquals("the saved path must still point at the variant",
                dir.absolutePath, fakePrefs._sherpaModelPath(entryId).value)
        }

    @Test
    fun `a delete during a fresh download is refused and the cancel path leaves it deletable`() =
        runVmTest {
            val dir = installVariant()
            buildWithCollector()
            awaitPresence()
            viewModel.showDeleteDialog(entryId, variantName)

            viewModel.startDownload(entryId, variantName)
            await("the download slot to open") {
                viewModel.catalogStates.value[entryId]
                    ?.variantDownloadStates?.get(variantName)?.isDownloading == true
            }

            viewModel.confirmDelete(entryId)

            awaitDeleteVerdict("the mid-download delete confirm to answer")
            assertTrue("the refusal must surface, got: $snackbars",
                snackbars.any { it.text.startsWith(refusalText()) })
            assertTrue("the install must survive the refused delete", dir.isDirectory)

            // Cancel stays the way to stop the transfer; after it, the
            // delete proceeds on a quiet variant.
            awaitProgressDeliveryVerified()
            ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
                modelKey = entryId, variant = variantName,
                downloadState = DownloadState.Cancelled("User cancelled"),
                isRevisionUpdate = false))
            await("the download slot to close") {
                viewModel.catalogStates.value[entryId]
                    ?.variantDownloadStates?.get(variantName)?.isDownloading != true
            }

            viewModel.confirmDelete(entryId)

            await("the accepted delete to finish") { !dir.exists() }
            // The snackbar is a cross-thread append: await the DELETED
            // verdict specifically; the mid-download refusal is still in
            // the accumulating list and would satisfy an either-verdict
            // wait instantly.
            await("the deleted snackbar to arrive") {
                snackbars.any { it.text.startsWith(deletedTextPrefix()) }
            }
            assertTrue("the delete must be accepted after cancel, got: $snackbars",
                snackbars.any { it.text.startsWith(deletedTextPrefix()) })
        }

    @Test
    fun `deleting a variant clears its acceptance records`() = runVmTest {
        val dir = installVariant()
        fakePrefs._sherpaModelPath(entryId).value = dir.absolutePath
        buildWithCollector()
        awaitPresence()
        RevisionAcceptanceStore.record(dirName, "encoder.int8.onnx", newSha)

        viewModel.showDeleteDialog(entryId, variantName)
        viewModel.confirmDelete(entryId)

        await("the accepted delete to finish") { !dir.exists() }
        awaitDeleteVerdict("the deleted snackbar") // the accept arm answered
        assertTrue("the delete must be accepted on a quiet variant, got: $snackbars",
            snackbars.any { it.text.startsWith(deletedTextPrefix()) })
        assertTrue("a deleted variant must leave no acceptance rows (dirName=$dirName, " +
                "rows=${RevisionAcceptanceStore.acceptedFor(dirName)})",
            RevisionAcceptanceStore.acceptedFor(dirName).isEmpty())
        assertFalse("the variant must leave the card",
            viewModel.catalogStates.value[entryId]?.downloadedVariants?.contains(variantName) == true)
    }

    @Test
    fun `the SPI dialog confirm rides the same refusal`() = runVmTest {
        val dir = installVariant()
        buildWithCollector()
        awaitPresence()

        viewModel.startDownload(entryId, variantName)
        await("the download slot to open") {
            viewModel.catalogStates.value[entryId]
                    ?.variantDownloadStates?.get(variantName)?.isDownloading == true
        }

        // The debug SPI's dialog ops: open + confirm through the exact
        // bridge the receiver drives (wired in the ViewModel's init).
        assertTrue(DialogSpiBridge.openDeleteConfirm?.invoke(entryId, variantName) == true)
        assertTrue(DialogSpiBridge.confirmDelete?.invoke() == true)

        awaitDeleteVerdict("the SPI delete confirm to answer")
        assertTrue("the refusal must surface through the SPI leg, got: $snackbars",
            snackbars.any { it.text.startsWith(refusalText()) })
        assertTrue("the install must survive the refused SPI delete", dir.isDirectory)
    }

    @Test
    fun `a ViewModel rebuilt mid-update keeps guard and card through its first sweep`() =
        runVmTest {
            val dir = installVariant()
            stubDriftedEncoder()
            val key = RevisionNoticeUi.key(entryId, variantName)

            // ViewModel A taps the update the usual way; the service job
            // runs (the runner is live in this process).
            buildWithCollector()
            awaitPresence()
            viewModel.checkCatalogRevisions()
            await("the update offer") { viewModel.revisionNotices.value[key] is RevisionNoticeUi.Available }
            viewModel.startRevisionUpdate(entryId, variantName)
            await("the in-flight notice") { viewModel.revisionNotices.value[key] is RevisionNoticeUi.InProgress }
            await("the acceptance rows to land the tap's") {
                RevisionAcceptanceStore.acceptedFor(dirName) ==
                    mapOf("encoder.int8.onnx" to listOf(newSha))
            }
            ExtractionService.claimTransferForTest(entryId, variantName)
            awaitProgressDeliveryVerified(isRevisionUpdate = true)

            // The recreation: a NEW ViewModel on the same shared holder,
            // holding exactly the mid-update process state (rows on disk,
            // InProgress in the holder, no slot of its own, no tap).
            buildWithCollector()
            awaitProgressDeliveryVerified(isRevisionUpdate = true)

            // The rebuilt ViewModel's FIRST gesture sweep must neither
            // drop the running update's notice nor dim its card.
            viewModel.checkCatalogRevisions()
            await("the sweep to finish") { !viewModel.checkingUpdates.value }
            assertTrue("the running update's notice must survive the rebuilt ViewModel's first sweep " +
                    "(got ${viewModel.revisionNotices.value[key]})",
                viewModel.revisionNotices.value[key] is RevisionNoticeUi.InProgress)
            assertTrue("the card must keep rendering the update as running (the slot's isDownloading)",
                viewModel.catalogStates.value[entryId]?.variantDownloadStates
                    ?.get(variantName)?.isDownloading == true)

            viewModel.showDeleteDialog(entryId, variantName)
            viewModel.confirmDelete(entryId)

            awaitDeleteVerdict("the post-sweep delete confirm to answer")
            assertTrue("the refusal must surface after the sweep, got: $snackbars",
                snackbars.any { it.text.startsWith(refusalText()) })
            assertTrue("no deleted snackbar may fire mid-update, got: $snackbars",
                snackbars.none { it.text.startsWith(deletedTextPrefix()) })
            assertTrue("the install must survive the refused delete", dir.isDirectory)

            // The terminal emission opens the guard again: the update
            // lands, the notice clears, and a later delete is a
            // quiet-variant delete.
            ExtractionService.releaseTransferForTest(entryId, variantName)
            awaitProgressDeliveryVerified(isRevisionUpdate = true)
            ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
                modelKey = entryId, variant = variantName,
                downloadState = DownloadState.Complete(dir), isRevisionUpdate = true))
            await("the notice to clear") { viewModel.revisionNotices.value[key] == null }
            await("the slot to close") {
                viewModel.catalogStates.value[entryId]
                    ?.variantDownloadStates?.get(variantName)?.isDownloading != true
            }
            viewModel.confirmDelete(entryId)
            await("the accepted delete to finish") { !dir.exists() }
            await("the deleted snackbar to arrive") {
                snackbars.any { it.text.startsWith(deletedTextPrefix()) }
            }
        }

    @Test
    fun `a download dispatch that fails clears the slot it opened`() = runVmTest {
        val dir = installVariant()
        buildWithCollector()
        awaitPresence()

        // The plain lane's mirror of the update lane's dispatch-failure
        // test: the tap's synchronous slot write must not outlive a
        // dispatch that never reached the service (the review gate's
        // symmetry finding; a wedged claim refuses every delete until
        // process death), and the cause lands on the slot's errorMessage.
        every { mockContext.startForegroundService(any()) } throws
            RuntimeException("background start refused")
        viewModel.startDownload(entryId, variantName)

        await("the slot to stop claiming a download") {
            viewModel.catalogStates.value[entryId]?.variantDownloadStates
                ?.get(variantName)?.isDownloading != true
        }
        await("the slot to carry the cause") {
            viewModel.catalogStates.value[entryId]?.variantDownloadStates
                ?.get(variantName)?.errorMessage != null
        }
        assertTrue("the install must survive the failed dispatch", dir.isDirectory)
    }

    @Test
    fun `a delete on a transfer the ViewModel never started is refused`() =
        runVmTest {
            val dir = installVariant()
            buildWithCollector()
            awaitPresence()

            // The 2026-12-29 device finding's shape: the debug SPI
            // dispatches the service intent directly, so this ViewModel
            // starts nothing (no slot write, no notice); the service job
            // runs and its progress re-derives the slot from payload
            // alone.
            ExtractionService.claimTransferForTest(entryId, variantName)
            awaitProgressDeliveryVerified()

            assertTrue(DialogSpiBridge.openDeleteConfirm?.invoke(entryId, variantName) == true)
            assertTrue(DialogSpiBridge.confirmDelete?.invoke() == true)

            awaitDeleteVerdict("the not-started-transfer delete confirm to answer")
            assertTrue("the refusal must surface for a transfer the ViewModel never started, got: $snackbars",
                snackbars.any { it.text.startsWith(refusalText()) })
            assertTrue("the install must survive the refused delete", dir.isDirectory)
            assertTrue("the card must keep the variant",
                viewModel.catalogStates.value[entryId]?.downloadedVariants?.contains(variantName) == true)

            // The guard opens exactly when the transfer ends: cancel, then
            // a quiet-variant delete is accepted.
            ExtractionService.releaseTransferForTest(entryId, variantName)
            ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
                modelKey = entryId, variant = variantName,
                downloadState = DownloadState.Cancelled("User cancelled"),
                isRevisionUpdate = false))
            await("the transfer signal to clear") {
                viewModel.catalogStates.value[entryId]
                    ?.variantDownloadStates?.get(variantName)?.isDownloading != true
            }
            assertTrue(DialogSpiBridge.openDeleteConfirm?.invoke(entryId, variantName) == true)
            assertTrue(DialogSpiBridge.confirmDelete?.invoke() == true)
            await("the accepted delete to finish") { !dir.exists() }
            await("the deleted snackbar to arrive") {
                snackbars.any { it.text.startsWith(deletedTextPrefix()) }
            }
        }

    @Test
    fun `a clear refuses with its own neutral copy while a transfer runs`() =
        runVmTest {
            val dir = installVariant()
            buildWithCollector()
            awaitPresence()

            // The clear lanes' refusal shares the delete predicate but
            // not its copy: the delete string's tail tells the user to
            // DELETE again, an instruction with no meaning on a Clear
            // tap (TASK-1355 AC#1). The service-side owner is the only
            // signal the lane needs (a transfer the ViewModel never
            // started refuses exactly like its own).
            ExtractionService.claimTransferForTest(entryId, variantName)

            viewModel.clearOrphanedFiles(entryId, variantName)

            await("the clear refusal to surface", state = { "snackbars=$snackbars" }) {
                snackbars.any { it.text.startsWith(clearRefusalText()) }
            }
            assertTrue("no delete-lane copy may ride the clear refusal, got: $snackbars",
                snackbars.none { it.text.startsWith(refusalText()) })
            assertTrue("the install must survive the refused clear", dir.isDirectory)
        }

    private fun clearRefusalText(): String = "str:${R.string.model_clear_transfer_active}"

    // ==================== TASK-1356: acceptance rows vs their bytes ====================

    /**
     * The three delete-arm shapes the TASK-1345 review left behind: rows
     * whose bytes are NOT on the disk the rows describe survive the
     * delete. Each test reproduces its shape and pins the discriminator's
     * verdict (clear when the last byte is gone, keep when a byte the
     * rows describe is still live). The fixture is this class's own: the
     * real catalog, the real store, hand-built files.
     */

    private val llmEntryId = "llm"
    private val gemmaVariantName = "gemma-4-e2b"

    private fun gemmaVariant() = BundledCatalog.byId(llmEntryId)!!.variant(gemmaVariantName)!!

    private fun gemmaFileName() = gemmaVariant().files.first().name

    /** A linked record vouching the smoothquant card's presence from an
     *  external copy (the TASK-801 link, the shape-1 trigger). */
    private fun linkedSmoothquantRecord(externalDir: File) = ExternalModelRecord(
        id = "linked-1356", displayName = "Linked copy", dir = externalDir.absolutePath,
        family = ModelFamily.TRANSDUCER, modelType = "nemo_transducer",
        languages = listOf("en"), source = ExternalModelSource.LOCAL, sourceUrl = null,
        files = emptyMap(), sizeBytes = 0L, importedAt = 0L,
        linkedCatalog = LinkedCatalogRef(entryId, dirName),
    )

    @Test
    fun `the linked-record delete clears rows whose bytes are externally wiped`() = runVmTest {
        installVariant()
        val externalDir = File(filesRoot, "external/linked-copy").apply { mkdirs() }
        recordsProvider.setRecords(
            recordsProvider.records.value + linkedSmoothquantRecord(externalDir))
        // The bytes are gone BEFORE the delete: the linked record is the
        // only thing still vouching presence.
        assertTrue(
            File(File(filesRoot, "parakeet-tdt"), dirName).deleteRecursively())
        RevisionAcceptanceStore.record(dirName, "encoder.int8.onnx", newSha)
        buildWithCollector()

        viewModel.showDeleteDialog(entryId, variantName)
        viewModel.confirmDelete(entryId)

        await("the linked delete to answer", state = { "snackbars=$snackbars" }) {
            snackbars.any { it.text.startsWith("str:${R.string.external_deleted}:") }
        }
        assertTrue("wiped bytes must take their rows, got " +
                RevisionAcceptanceStore.acceptedFor(dirName),
            RevisionAcceptanceStore.acceptedFor(dirName).isEmpty())
    }

    @Test
    fun `the gemma not-deleted arm clears rows once the twin sweep consumed the last bytes`() = runVmTest {
        val variant = gemmaVariant()
        val modelsDir = File(filesRoot, "models")
        RevisionAcceptanceStore.record(variant.dirName, gemmaFileName(), newSha)
        // Only the twins hold bytes: both candidate layouts are absent,
        // the twin sweep consumes them, deletedAny stays false.
        val staging = File(modelsDir, UpdateDirNames.stagingName(variant.dirName))
            .apply { mkdirs(); File(this, gemmaFileName()).writeText("staging") }
        val old = File(modelsDir, UpdateDirNames.oldName(variant.dirName))
            .apply { mkdirs(); File(this, gemmaFileName()).writeText("old") }
        buildWithCollector()

        viewModel.showDeleteDialog(llmEntryId, gemmaVariantName)
        viewModel.confirmDelete(llmEntryId)

        await("the twin sweep to consume the last bytes and the rows to clear") {
            !staging.exists() && !old.exists() &&
                RevisionAcceptanceStore.acceptedFor(variant.dirName).isEmpty()
        }
        assertTrue("the last bytes' rows must go with them, got " +
                RevisionAcceptanceStore.acceptedFor(variant.dirName),
            RevisionAcceptanceStore.acceptedFor(variant.dirName).isEmpty())
    }

    @Test
    fun `a failed reclaim keeps the rows of its still-live saved-path copy`() = runVmTest {
        val dir = installVariant()
        // A validating saved-path copy the reclaim cannot remove: the
        // read-only dir defeats the file unlink, deleteRecursively
        // answers false and the copy's bytes stay.
        val savedDir = File(filesRoot, "saved-copy/$dirName")
            .apply { mkdirs() }
        BundledCatalog.byId(entryId)!!.variant(variantName)!!.files
            .forEach { File(savedDir, it.name).writeText("saved copy") }
        assertTrue(savedDir.setWritable(false))
        fakePrefs._sherpaModelPath(entryId).value = savedDir.absolutePath
        RevisionAcceptanceStore.record(dirName, "encoder.int8.onnx", newSha)
        buildWithCollector()
        awaitPresence()

        viewModel.showDeleteDialog(entryId, variantName)
        viewModel.confirmDelete(entryId)

        awaitDeleteVerdict("the deleted snackbar")
        assertTrue("the storage copy must be gone", !dir.exists())
        assertTrue("the reclaim must have failed on the read-only copy",
            savedDir.isDirectory && File(savedDir, "encoder.int8.onnx").isFile)
        assertTrue("live copy bytes keep their rows, got " +
                RevisionAcceptanceStore.acceptedFor(dirName),
            RevisionAcceptanceStore.acceptedFor(dirName)["encoder.int8.onnx"] == listOf(newSha))
        savedDir.setWritable(true)
    }

    @Test
    fun `a live byte keeps its rows and the load gate keeps accepting them`() = runVmTest {
        val variant = gemmaVariant()
        val modelsDir = File(filesRoot, "models")
        val dirFormDir = File(modelsDir, variant.dirName)
        val file = File(dirFormDir, gemmaFileName())
        dirFormDir.mkdirs()
        file.writeText("live bytes")
        // The dir-form byte is undeletable (read-only parent); the legacy
        // flat copy is present and deletable, so the arm answers its
        // deleted snackbar while the dir-form byte stays live.
        File(modelsDir, gemmaFileName()).writeText("legacy bytes")
        assertTrue(dirFormDir.setWritable(false))
        RevisionAcceptanceStore.record(variant.dirName, gemmaFileName(), newSha)
        buildWithCollector()

        viewModel.showDeleteDialog(llmEntryId, gemmaVariantName)
        viewModel.confirmDelete(llmEntryId)

        awaitDeleteVerdict("the deleted snackbar")
        assertTrue("the live byte must survive the failed delete", file.isFile)
        assertTrue("rows whose bytes ARE the live dir's must keep, got " +
                RevisionAcceptanceStore.acceptedFor(variant.dirName),
            RevisionAcceptanceStore.acceptedFor(variant.dirName)[gemmaFileName()] == listOf(newSha))
        assertTrue("the load gate must keep accepting the live byte's sha",
            ModelDirIntegrity.healedAcceptablePinSets(variant)[gemmaFileName()]
                ?.contains(newSha) == true)
        dirFormDir.setWritable(true)
    }
}
