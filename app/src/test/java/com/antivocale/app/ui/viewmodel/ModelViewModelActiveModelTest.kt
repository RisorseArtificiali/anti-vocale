package com.antivocale.app.ui.viewmodel

import com.antivocale.app.testing.attachBundledCatalog
import com.antivocale.app.testing.mockStrContext
import android.content.Context
import com.antivocale.app.R
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.staticRegistry
import io.mockk.mockk
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

/**
 * Unit tests proving that a preference change propagates reactively into
 * [ModelViewModel.uiState] through the REAL [ActiveModelRepository]
 * (TASK-258 acceptance #4).
 *
 * Construction follows the house LogsViewModel pattern: a
 * [StandardTestDispatcher] is installed as Main in [setup] and reset in
 * [tearDown]. [FakePreferencesManager] and [ActiveModelRepository] are real;
 * every other constructor dependency (token/backend/llm/share-target
 * managers) is a relaxed mockk, and the @ApplicationContext Context is a
 * mockk with filesDir pointed at a real empty temp directory so the init-time
 * download-state scans touch real (nonexistent) paths instead of mocked Files.
 *
 * ModelViewModel's init block calls loadSavedModelPath() itself, so the
 * collector is already running once construction returns; the tests only
 * drain the dispatcher with runCurrent() around preference mutations.
 *
 * getString is stubbed to "str:<resId>[:<args>]" so statusMessage assertions
 * can distinguish the "model ready" resource from the "model not found" one
 * without Robolectric.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModelViewModelActiveModelTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private lateinit var fakePrefs: FakePreferencesManager
    private lateinit var viewModel: ModelViewModel

    /** Real empty dir backing the mocked Context's filesDir. */
    private val filesRoot = Files.createTempDirectory("mvm-files").toFile()

    private val mockContext: Context = mockStrContext(filesRoot)

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        fakePrefs = FakePreferencesManager()
        // The catalog-driven downloaders resolve through BundledCatalog: serve
        // the real bundled asset and round-trip as applicationContext.
        attachBundledCatalog(mockContext)
        val sharedDemoter = com.antivocale.app.transcription.SilentModelDemoter(fakePrefs)
        viewModel = register(ModelViewModel(
            preferencesManager = fakePrefs,
            activeModelRepository = ActiveModelRepository(fakePrefs, mockContext, staticRegistry(), FakeExternalRecordsProvider()),
            tokenManager = mockk(relaxed = true),
            backendManager = mockk(relaxed = true),
            llmManager = mockk(relaxed = true),
            shareTargetManager = mockk(relaxed = true),
            shareShortcutManager = mockk(relaxed = true),
            ctx = mockContext,
            backendRegistry = staticRegistry(),
            externalModelStore = com.antivocale.app.data.ExternalModelStore(fakePrefs),
            recordsProvider = com.antivocale.app.data.FakeExternalRecordsProvider(),
            externalModelImporter = com.antivocale.app.data.ExternalModelImporter(
                store = com.antivocale.app.data.ExternalModelStore(fakePrefs),
                filesRoot = { filesRoot },
            ),
            litertLmUrlImporter = io.mockk.mockk(relaxed = true),
            externalCatalogRepository = io.mockk.mockk(relaxed = true),
            applicationScope = applicationScope,
            // TASK-675: real demoter over the same preferences.
            silentModelDemoter = sharedDemoter,
            modelActivator = com.antivocale.app.transcription.ModelActivator(
                fakePrefs,
                sharedDemoter,
                externalModelStore = com.antivocale.app.data.ExternalModelStore(fakePrefs),
                backendRegistry = staticRegistry(),
            ),
        ))

    }

    override fun afterTeardown() {
        filesRoot.deleteRecursively()
    }

    /**
     * Mechanical wiring proof: the collector started by init{} first sees the
     * default backend with no saved path (UiState cleared), then driving the
     * fake preferences to whisper-with-a-real-directory updates modelPath,
     * modelName and statusMessage through the real repository.
     *
     * The directory is real but contains no tokens.txt, so whisper validity
     * only requires exists()+isDirectory, hence the "ready" status message.
     * Whisper has a fixed catalog display name (whisper_title), so modelName is
     * the localized title rather than the directory name, and the ready message
     * embeds that title.
     */
    @Test
    fun `saved whisper model preference propagates into uiState through real repository`() = runTest {
        // init{} already launched loadSavedModelPath(); drain the default-backend emission
        runCurrent()
        assertEquals("", viewModel.uiState.value.modelPath)

        val modelDir = Files.createTempDirectory("whisper-test").toFile()
        fakePrefs._sherpaModelPath("whisper").value = modelDir.absolutePath
        fakePrefs._transcriptionBackend.value = "whisper"
        runCurrent()

        val state = viewModel.uiState.value
        assertEquals(modelDir.absolutePath, state.modelPath)
        assertEquals("str:${R.string.whisper_title}", state.modelName)
        assertEquals(
            "str:${R.string.backend_model_ready}:str:${R.string.whisper_title}",
            state.statusMessage
        )
    }

    @Test
    fun `an active cohere bundle labels with the repository's variant-aware name`() = runTest {
        // TASK-1164 slice 2: a cohere selection persists the cohere id plus
        // the KEYED variant directory (the pair every door writes now; the
        // interim's llm-id state is the startup carry-over's input, not a
        // live UI state). The "In use:" label is the repository's
        // variant-aware derivation, the same form the History row renders:
        // the entry's family title plus the variant's (the bare language
        // name alone names nothing standalone).
        runCurrent()
        val variantDir = java.io.File(
            filesRoot, "cohere-transcribe/cohere-transcribe-nano-it")
        variantDir.mkdirs()
        java.io.File(variantDir, "cohere.litertlm").writeText("stub-bundle-bytes")
        fakePrefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value = variantDir.absolutePath
        fakePrefs._transcriptionBackend.value = BuiltInBackendIds.COHERE_TRANSCRIBE
        runCurrent()

        assertEquals(
            "str:${R.string.cohere_transcribe_name} " +
                "str:${R.string.cohere_transcribe_nano_it_title}",
            viewModel.activeModelLabel.value,
        )
        // The same identity rides uiState.modelName (one derivation), and
        // the cohere row takes the DIRECTORY validity branch (isLlm false),
        // so the status is the catalog-ready form naming the model.
        assertEquals(viewModel.activeModelLabel.value, viewModel.uiState.value.modelName)
        assertEquals(
            "str:${R.string.backend_model_ready}:${viewModel.activeModelLabel.value}",
            viewModel.uiState.value.statusMessage)
    }

    @Test
    fun `backend switch mid-collection updates state reactively`() = runTest {
        // Collector running on the initial backend with a saved model path that
        // points at a real directory (whisper: valid -> "ready" status message).
        val whisperDir = Files.createTempDirectory("whisper-initial").toFile()
        fakePrefs._transcriptionBackend.value = "whisper"
        fakePrefs._sherpaModelPath("whisper").value = whisperDir.absolutePath
        runCurrent()

        // Switch to a second backend that has a DIFFERENT saved model path.
        // The id is deliberately unregistered (no descriptor), so the generic
        // modelPath preference serves it and the file check fails: the same
        // path-derived-name semantics the retired gguf backend used to pin.
        fakePrefs._modelPath.value = "/models/gemma-4-e2b-it.taskml"
        fakePrefs._transcriptionBackend.value = "no-such-backend"
        runCurrent()

        // Assertions (profile: model fields + statusMessage; the stale-statusMessage
        // class is exactly what this task fixes, so the flip to "not found" is
        // asserted, not just the name/path pair).
        val state = viewModel.uiState.value
        assertEquals("/models/gemma-4-e2b-it.taskml", state.modelPath)
        assertEquals("gemma-4-e2b-it.taskml", state.modelName)
        assertEquals(
            "str:${R.string.backend_model_not_found}:gemma-4-e2b-it.taskml",
            state.statusMessage
        )
    }
}
