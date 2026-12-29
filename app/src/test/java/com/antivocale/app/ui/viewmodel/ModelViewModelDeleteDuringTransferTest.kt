package com.antivocale.app.ui.viewmodel

import android.content.Context
import com.antivocale.app.R
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.FakePreferencesManager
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
import com.antivocale.app.transcription.ModelActivator
import com.antivocale.app.transcription.SilentModelDemoter
import com.antivocale.app.transcription.staticRegistry
import com.antivocale.app.ui.components.RevisionNoticeUi
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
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
     *  ordered teardown). A REAL dispatcher, not the paused test one:
     *  SharedFlow replay=0 drops emissions that fire before a subscriber
     *  exists, and a collector on the test scheduler only subscribes at
     *  runCurrent - which an await whose FIRST predicate check already
     *  holds never runs (the fresh-download and records reds first
     *  presented as 30s timeouts with empty snackbars until this pinned
     *  the subscription before any await). */
    private val snackbarScope = register(CoroutineScope(SupervisorJob() + Dispatchers.Default))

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
        // SPI-driving siblings run; onCleared never fires in tests).
        DialogSpiBridge.resetForTest()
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

    /** Builds the ViewModel and starts collecting its snackbars. */
    private fun buildWithCollector() {
        viewModel = buildViewModel()
        snackbarScope.launch { viewModel.snackbarEvent.collect { if (it is ModelViewModel.SnackbarEvent.Message) snackbars.add(it) } }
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
            // the completion the ViewModel's update arm consumes.
            assertTrue(staging.renameTo(dir))
            oldTwin.deleteRecursively()
            ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
                modelKey = entryId, variant = variantName,
                downloadState = DownloadState.Complete(dir), isRevisionUpdate = true))

            await("the notice to clear") { viewModel.revisionNotices.value[key] == null }
            await("the download slot to close") {
                viewModel.catalogStates.value[entryId]
                    ?.variantDownloadStates?.get(variantName)?.isDownloading != true
            }
            // Terminal invariant: fully PRESENT with its records (the
            // delete was refused), never half-resurrected.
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
            ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
                modelKey = entryId, variant = variantName,
                downloadState = DownloadState.Cancelled("User cancelled")))
            await("the download slot to close") {
                viewModel.catalogStates.value[entryId]
                    ?.variantDownloadStates?.get(variantName)?.isDownloading != true
            }

            viewModel.confirmDelete(entryId)

            await("the accepted delete to finish") { !dir.exists() }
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
}
