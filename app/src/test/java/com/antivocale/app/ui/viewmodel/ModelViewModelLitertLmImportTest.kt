package com.antivocale.app.ui.viewmodel

import com.antivocale.app.testing.RepoFiles
import com.antivocale.app.testing.await
import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.ExternalModelImporter
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.LitertLmFile
import com.antivocale.app.data.LitertLmUrlImporter
import com.antivocale.app.data.PreferencesManagerImpl
import com.antivocale.app.transcription.staticRegistry
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import com.antivocale.app.testing.TempDataStoreRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

/**
 * TASK-373 (device-free): the litert-lm URL import must persist model_path and
 * backend "llm" into the REAL DataStore file (same guarantee class as the
 * USE-button persistence test for GH #23 route 3), and a listing failure must
 * leave preferences untouched.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ModelViewModelLitertLmImportTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private val backendKey = stringPreferencesKey("transcription_backend")
    private val modelPathKey = stringPreferencesKey("model_path")

    @get:Rule
    val ds = TempDataStoreRule("prefs-litertlm")
    private val dataStore: DataStore<Preferences> get() = ds.dataStore
    private val context: Context get() = ds.context
    private val prefs: PreferencesManagerImpl get() = ds.prefs
    private lateinit var viewModel: ModelViewModel

    private val importer = mockk<LitertLmUrlImporter>()

    private fun catalogJson(): String {
        return RepoFiles.readText("src/main/assets/models_catalog.json")
    }

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(testDispatcher)

        val assetManager = mockk<android.content.res.AssetManager>(relaxed = true)
        every { assetManager.open(any()) } answers {
            ByteArrayInputStream(catalogJson().toByteArray(Charsets.UTF_8))
        }
        val mockContext = mockk<Context>(relaxed = true) {
            every { filesDir } returns context.filesDir
            every { assets } returns assetManager
            every { getString(any()) } answers { "str:${args[0]}" }
            every { getString(any(), *anyVararg()) } answers {
                val formatArgs = (args.getOrNull(1) as? Array<*>)?.joinToString(",") ?: ""
                "str:${args[0]}:$formatArgs"
            }
        }
        every { mockContext.applicationContext } returns mockContext
        com.antivocale.app.data.catalog.BundledCatalog.attach(mockContext)
        val sharedDemoter = com.antivocale.app.transcription.SilentModelDemoter(prefs)
        viewModel = register(ModelViewModel(
            preferencesManager = prefs,
            activeModelRepository = ActiveModelRepository(prefs, mockContext, staticRegistry(), FakeExternalRecordsProvider()),
            tokenManager = mockk(relaxed = true),
            backendManager = mockk(relaxed = true),
            llmManager = mockk(relaxed = true),
            shareTargetManager = mockk(relaxed = true),
            shareShortcutManager = mockk(relaxed = true),
            ctx = mockContext,
            backendRegistry = staticRegistry(),
            externalModelStore = ExternalModelStore(prefs),
            recordsProvider = com.antivocale.app.data.FakeExternalRecordsProvider(),
            externalModelImporter = ExternalModelImporter(
                store = ExternalModelStore(prefs),
                filesRoot = { Files.createTempDirectory("litertlm-ext").toFile() },
            ),
            litertLmUrlImporter = importer,
            externalCatalogRepository = mockk(relaxed = true),
            applicationScope = applicationScope,
            // TASK-675: real demoter over the same preferences.
            silentModelDemoter = sharedDemoter,
            modelActivator = com.antivocale.app.transcription.ModelActivator(
                prefs,
                sharedDemoter,
                externalModelStore = com.antivocale.app.data.ExternalModelStore(prefs),
                backendRegistry = staticRegistry(),
                ),
        ))
    }

    @Test
    fun `import persists model path and llm backend into the real DataStore`() = runTest {
        val downloaded = File.createTempFile("imported-model", ".litertlm").apply { writeBytes(ByteArray(8)) }
        every {
            importer.importFromUrl(any(), any(), any(), any(), any(), any(), any())
        } returns Result.success(downloaded)

        viewModel.importLitertLmFile(
            "https://huggingface.co/o/r", LitertLmFile("imported.litertlm", 8L))
        runCurrent()

        // importLitertLmFile runs on the real Dispatchers.IO; the wait rides
        // the shared self-diagnosing await (TASK-1299). The DataStore write
        // is a persistent observable, so the await cannot miss it; the state
        // lambda renders only synchronous reads (under runTest the render's
        // withTimeout rides the scheduler's virtual clock, so a suspend read
        // on an external dispatcher would expire it instantly). The uiState
        // mirror of the write is the hop AFTER it: its basename renders, per
        // the CI-log contract, never an absolute path.
        await("the import persists the backend into the real DataStore",
            state = {
                "litertLmImporting=${viewModel.uiState.value.litertLmImporting}" +
                    ", modelPath=${File(viewModel.uiState.value.modelPath).name}" +
                    ", modelName=${viewModel.uiState.value.modelName}" +
                    ", litertLmCandidates=${viewModel.uiState.value.litertLmCandidates.size}"
            }) {
            dataStore.data.first()[backendKey] != null
        }

        assertEquals("llm", dataStore.data.first()[backendKey])
        assertEquals(downloaded.absolutePath, dataStore.data.first()[modelPathKey])
        // Let the activeModelFlow collector (test dispatcher) settle before
        // asserting the UI mirror of the persisted state. The collector's name
        // is the llm descriptor's fixed localized label (mocked as "str:<id>"),
        // mirroring what happens for every backend after a selection.
        runCurrent()
        assertEquals(downloaded.absolutePath, viewModel.uiState.value.modelPath)
        assertTrue(viewModel.uiState.value.modelName.isNotBlank())
    }

    @Test
    fun `list failure leaves preferences untouched and clears importing state`() = runTest {
        every { importer.listModels(any()) } throws IllegalArgumentException("unsupported URL")

        // The failure arm's persistent observable: the snackbar event is
        // emitted AFTER the busy flag's clear, so receiving it proves the
        // IO coroutine ran to the end of that arm (awaiting the flag's SET
        // instead would race the instant throw: true lives microseconds).
        // The collector must be running before the call: SharedFlow has no
        // replay, an emission without a subscriber is lost.
        val events = mutableListOf<ModelViewModel.SnackbarEvent>()
        val collector = launch { viewModel.snackbarEvent.collect { events.add(it) } }
        runCurrent()

        viewModel.listLitertLmModels("https://example.com/nope")
        // TASK-1271 AC8: the shared self-diagnosing await. The 2026-12-25
        // full-suite reds of this test were a mid-chain IO stall running
        // out the retired private 5s loop (the clear is never LOST: the
        // flag's only writers in this test are the one coroutine's
        // sequential set and clear on a conflated StateFlow; deterministic
        // proof and the dose-response boundary in
        // ModelViewModelLitertLmImportDelayBytemanTest), so a budget that
        // absorbs real stalls plus a timeout that names the hops is the
        // correction. The state renders only synchronous reads: under
        // runTest the render's withTimeout rides the scheduler's virtual
        // clock, so a suspend read waiting on an external dispatcher would
        // expire it instantly (observed: state unreadable).
        await("the list failure surfaces its snackbar message",
            state = {
                "litertLmImporting=${viewModel.uiState.value.litertLmImporting}" +
                    ", candidates=${viewModel.uiState.value.litertLmCandidates.size}" +
                    ", snackbarEvents=${events.size}"
            }) {
            events.isNotEmpty()
        }
        collector.cancel()
        // First Message, with the raw events in the failure text: a future
        // init-time emission landing in the await window must fail with
        // the payloads visible, not an opaque single()-cardinality error.
        val received = events.filterIsInstance<ModelViewModel.SnackbarEvent.Message>()
        assertTrue("no snackbar message in $events", received.isNotEmpty())
        assertEquals("unsupported URL", received.first().text)

        assertEquals(null, dataStore.data.first()[backendKey])
        assertEquals(null, dataStore.data.first()[modelPathKey])
        assertTrue(!viewModel.uiState.value.litertLmImporting)
    }

    @Test
    fun `import start clears candidates atomically - the auto-import effect cannot refire`() = runTest {
        // TASK-390 (analysis recommendation): candidates are cleared in the SAME
        // uiState.update that sets the busy flag, before any suspension, so the
        // LaunchedEffect keyed on candidates.size sees 0 and never re-triggers on
        // recomposition mid-download (the 2026-08-23 double-start bug class).
        val downloaded = File.createTempFile("imported-model", ".litertlm").apply { writeBytes(ByteArray(8)) }
        every { importer.listModels(any()) } returns listOf(
            LitertLmFile("one.litertlm", 1L), LitertLmFile("two.litertlm", 2L))
        viewModel.listLitertLmModels("https://huggingface.co/o/r")
        // The listing's two candidates are a persistent observable (the busy
        // flag clears in the SAME update that sets them), so the shared
        // self-diagnosing await keys on them (TASK-1299).
        await("the repo listing lands its two candidates",
            state = {
                "litertLmCandidates=${viewModel.uiState.value.litertLmCandidates.size}" +
                    ", litertLmImporting=${viewModel.uiState.value.litertLmImporting}"
            }) {
            viewModel.uiState.value.litertLmCandidates.size == 2
        }

        val downloadGate = CountDownLatch(1)
        every { importer.importFromUrl(any(), any(), any(), any(), any(), any(), any()) } answers {
            // Simulate the download suspension: during it, the effect must see
            // zero candidates and a busy flag. The gate (TASK-1299) HOLDS the
            // window open until the test releases it, so the awaited pair is a
            // HELD state, not a pulse a stalled runner could miss (the retired
            // 300ms delay could lapse before the poll ever saw it).
            downloadGate.await()
            Result.success(downloaded)
        }
        val importJob = viewModel.importLitertLmFile("https://huggingface.co/o/r",
            viewModel.uiState.value.litertLmCandidates.first())
        // The start update runs on Dispatchers.IO: the await keys on the pair
        // the atomic update writes together (busy set + candidates cleared, the
        // TASK-390 invariant itself), and the finally cancels the job and
        // releases the gate on every path so the IO thread is never parked
        // past the method and the real success tail cannot run into teardown.
        try {
            await("the import start sets the busy flag with the candidates cleared",
                state = {
                    "litertLmImporting=${viewModel.uiState.value.litertLmImporting}" +
                        ", litertLmCandidates=${viewModel.uiState.value.litertLmCandidates.size}"
                }) {
                val started = viewModel.uiState.value
                started.litertLmImporting && started.litertLmCandidates.isEmpty()
            }
        } finally {
            // Cancel BEFORE releasing: the parked answer is a blocking latch
            // await no cancel can interrupt, so the cancelled job dies at its
            // next suspension point (the DataStore edit) instead of running
            // the real success tail into teardown. The retired 300ms delay
            // let the teardown cancel win that race deterministically; this
            // restores it (review nit on TASK-1299).
            importJob.cancel()
            downloadGate.countDown()
        }
    }
}
