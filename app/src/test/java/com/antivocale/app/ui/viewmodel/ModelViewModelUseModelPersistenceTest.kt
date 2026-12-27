package com.antivocale.app.ui.viewmodel

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.antivocale.app.R
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.ExternalModelImporter
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.PreferencesManagerImpl
import com.antivocale.app.transcription.SherpaModelManager
import com.antivocale.app.transcription.staticRegistry
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import com.antivocale.app.testing.TempDataStoreRule
import com.antivocale.app.testing.attachBundledCatalog
import com.antivocale.app.testing.await
import com.antivocale.app.testing.mockStrContext
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

/**
 * TASK-342 defect 1: the Model tab USE button must persist the backend selection
 * into the REAL DataStore file, not just flip the UI. The first test replays the
 * exact device scenario at unit level: the persisted backend is a dangling
 * external id and the user taps USE on a downloaded catalog variant; the write
 * must land in the DataStore (read back from the same store instance, byte for
 * byte the file the app ships). The second test pins the failure branch: when no
 * valid model directory resolves, the skip must be LOUD (a user-visible message),
 * not a silent no-op that leaves the previous (possibly dangling) backend active.
 *
 * Construction follows ModelViewModelActiveModelTest, but preferences go through
 * a real temp-file DataStore via [PreferencesManagerImpl]'s injected-store seam
 * (same pattern as PreferencesManagerMigrationTest).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ModelViewModelUseModelPersistenceTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private val backendKey = stringPreferencesKey("transcription_backend")
    private val sherpaWhisperKey = stringPreferencesKey("sherpa_model_path_whisper")
    private val cohereKeyedPathKey = stringPreferencesKey("sherpa_model_path_cohere-transcribe")
    private val genericModelPathKey = stringPreferencesKey("model_path")

    @get:Rule
    val ds = TempDataStoreRule("prefs-use")
    private val context: Context get() = ds.context
    private val dataStore: DataStore<Preferences> get() = ds.dataStore
    private val prefs: PreferencesManagerImpl get() = ds.prefs
    private lateinit var viewModel: ModelViewModel

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(testDispatcher)

        val mockContext = mockStrContext(context.filesDir)
        attachBundledCatalog(mockContext)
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
                filesRoot = { Files.createTempDirectory("use-model-ext").toFile() },
            ),
            litertLmUrlImporter = io.mockk.mockk(relaxed = true),
            externalCatalogRepository = io.mockk.mockk(relaxed = true),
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

    /** Files of the whisper "small" variant, non-empty so the sidecar check passes. */
    private fun whisperSmallDir(): File {
        val dir = File(
            SherpaModelManager.of("whisper").getModelStorageDir(context),
            "sherpa-onnx-whisper-small",
        )
        dir.mkdirs()
        listOf(
            "small-encoder-attn.int8.onnx",
            "small-decoder-attn.int8.onnx",
            "small-tokens.txt",
        ).forEach { File(dir, it).writeText("placeholder") }
        return dir
    }

    @Test
    fun `a cohere use composes the entry title in the selected-message snackbar`() = runTest {
        // TASK-1225: the cohere USE route is a standalone surface; the
        // variant title alone ("Italiano") names nothing there. The 1224
        // storage shape: the catalog bundle file inside the cohere variant
        // dir, so the ladder's disk probes resolve it.
        dataStore.edit { it[backendKey] = "external:gone-id" }
        prefs.initialize()
        runCurrent()

        val bundle = File(
            File(context.filesDir, "cohere-transcribe"),
            "cohere-transcribe-nano-it/cohere-transcribe-2.0-nano_it_int8.litertlm")
        bundle.parentFile!!.mkdirs()
        bundle.writeText("stub-bundle-bytes")

        val events = mutableListOf<ModelViewModel.SnackbarEvent>()
        val collector = launch { viewModel.snackbarEvent.collect { events.add(it) } }
        viewModel.useModel(
            com.antivocale.app.transcription.BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-it")
        runCurrent()
        // activateCatalog writes through the real DataStore's IO scope,
        // which the virtual-time scheduler cannot advance (the first
        // test's note): poll real time until the selection lands. Await
        // the EVENT itself, not a proxy state: the snackbar's delivery
        // to the collector rides one more scheduler tick than the
        // modelName write, and asserting immediately after a modelName
        // observation is the TASK-1299 bistability class on a loaded
        // runner; the poll's runCurrent drains the collector
        // deterministically, so this await cannot race.
        val expected = "str:${R.string.model_selected_message}:" +
            "str:${R.string.cohere_transcribe_name} " +
            "(str:${R.string.cohere_transcribe_nano_it_title})"
        await("the composed selected-message snackbar to land") {
            events.any {
                it is ModelViewModel.SnackbarEvent.Message && it.text == expected
            }
        }
        assertTrue(
            "Expected the composed selected-message snackbar, got: $events",
            events.any {
                it is ModelViewModel.SnackbarEvent.Message && it.text == expected
            })
        collector.cancel()

        // TASK-1164 slice 2: one identity. The USE on the cohere entry
        // persists the cohere id plus the KEYED variant directory (the
        // same pair the shortcut writes), never the llm lane: a Gemma
        // selection's generic slot survives a Cohere one and the reverse.
        await("the backend write to land in the real DataStore") {
            dataStore.data.first()[backendKey] ==
                com.antivocale.app.transcription.BuiltInBackendIds.COHERE_TRANSCRIBE
        }
        val stored = dataStore.data.first()
        assertEquals(
            com.antivocale.app.transcription.BuiltInBackendIds.COHERE_TRANSCRIBE,
            stored[backendKey])
        assertEquals("the keyed lane receives the variant directory",
            bundle.parentFile!!.absolutePath, stored[cohereKeyedPathKey])
        assertTrue("the generic gemma lane receives nothing",
            stored[genericModelPathKey] == null)
    }

    @Test
    fun `useModel persists backend and model path into the real DataStore from a dangling external pref`() = runTest {
        // Device scenario: the persisted backend is a deleted external model.
        dataStore.edit { it[backendKey] = "external:gone-id" }
        prefs.initialize()
        runCurrent()

        val dir = whisperSmallDir()
        viewModel.useModel("whisper", "small")
        runCurrent()

        // The DataStore's own scope runs on REAL Dispatchers.IO, which the
        // virtual-time scheduler does not advance: poll (real time) until
        // the write lands (the drain between the two edits is the shared
        // helper's runCurrent).
        await("the backend write to land in the real DataStore") {
            dataStore.data.first()[backendKey] == "whisper"
        }
        val stored = dataStore.data.first()
        assertEquals("whisper", stored[backendKey])
        assertEquals(dir.absolutePath, stored[sherpaWhisperKey])
    }

    @Test
    fun `useModel with stale catalog modelPath whose dir vanished does not select a missing model`() = runTest {
        dataStore.edit { it[backendKey] = "external:gone-id" }
        prefs.initialize()
        runCurrent()

        // Seed a stale catalog state the way a completed download does: refresh the
        // entry while the dir exists, then delete the dir behind the ViewModel's back
        // (device scenario: files removed outside the app between scans).
        val dir = whisperSmallDir()
        viewModel.refreshCatalogEntries()
        await("the refreshed catalog model path to land") {
            viewModel.catalogStates.value["whisper"]?.modelPath != null
        }
        assertEquals(dir.absolutePath, viewModel.catalogStates.value["whisper"]?.modelPath)
        dir.deleteRecursively()

        val events = mutableListOf<ModelViewModel.SnackbarEvent>()
        val collector = launch { viewModel.snackbarEvent.collect { events.add(it) } }
        viewModel.useModel("whisper", "small")
        runCurrent()

        assertTrue(
            "Expected a missing-files snackbar event, got: $events",
            events.any {
                it is ModelViewModel.SnackbarEvent.Message &&
                    it.text.startsWith("str:${R.string.model_use_missing_files}")
            }
        )
        // The stale path must not be persisted as the active selection.
        assertEquals("external:gone-id", dataStore.data.first()[backendKey])
        assertEquals(null, dataStore.data.first()[sherpaWhisperKey])
        collector.cancel()
    }

    @Test
    fun `useModel with no valid model directory is loud instead of a silent no-op`() = runTest {
        dataStore.edit { it[backendKey] = "external:gone-id" }
        prefs.initialize()
        runCurrent()

        // Directory exists but is INVALID (tokens file missing): no path resolves.
        val dir = File(
            SherpaModelManager.of("whisper").getModelStorageDir(context),
            "sherpa-onnx-whisper-small",
        )
        dir.mkdirs()
        File(dir, "small-encoder-attn.int8.onnx").writeText("placeholder")

        val events = mutableListOf<ModelViewModel.SnackbarEvent>()
        val collector = launch { viewModel.snackbarEvent.collect { events.add(it) } }
        viewModel.useModel("whisper", "small")
        runCurrent()

        assertTrue(
            "Expected a missing-files snackbar event, got: $events",
            events.any {
                it is ModelViewModel.SnackbarEvent.Message &&
                    it.text.startsWith("str:${R.string.model_use_missing_files}")
            }
        )
        // The dangling external preference must NOT silently remain the active
        // choice the user believes was replaced... but with no valid model there is
        // nothing to switch to; the assertion is that the UI did not flip either.
        assertEquals("external:gone-id", dataStore.data.first()[backendKey])
        collector.cancel()
    }
}
