package com.antivocale.app.ui.viewmodel

import com.antivocale.app.testing.RepoFiles
import android.content.Context
import com.antivocale.app.R
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.transcription.staticRegistry
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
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

    private fun catalogJson(): String =
        RepoFiles.readText("src/main/assets/models_catalog.json")

    private val mockContext: Context = mockk<Context>(relaxed = true) {
        every { filesDir } returns filesRoot
        every { getString(any()) } answers { "str:${args[0]}" }
        // The vararg arrives in args[1] as a single Array; render its elements.
        every { getString(any(), *anyVararg()) } answers {
            val formatArgs = (args.getOrNull(1) as? Array<*>)?.joinToString(",") ?: ""
            "str:${args[0]}:$formatArgs"
        }
    }

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        fakePrefs = FakePreferencesManager()
        // The catalog-driven downloaders resolve through BundledCatalog, so the
        // mocked Context must serve the real bundled asset (read from disk, same
        // probing as BundledModelCatalogTest) and round-trip as its own
        // applicationContext.
        val assetManager = mockk<android.content.res.AssetManager>(relaxed = true)
        every { assetManager.open(any()) } answers {
            ByteArrayInputStream(catalogJson().toByteArray(Charsets.UTF_8))
        }
        every { mockContext.assets } returns assetManager
        every { mockContext.applicationContext } returns mockContext
        com.antivocale.app.data.catalog.BundledCatalog.attach(mockContext)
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
    fun `an active cohere bundle labels with the entry and variant titles composed`() = runTest {
        // TASK-1224: the cohere variant titles are bare LANGUAGE names
        // ("Italiano"), right under the entry header on the card but
        // meaningless standalone; the Models "In use:" line must name the
        // MODEL, composing the entry title with the variant's. The
        // maintainer's shape: the llm backend id with a bundle path inside
        // the cohere storage tree (ActiveModelIdentity's laneEquivalent
        // seam resolves the variant), exactly how a cohere pick persists.
        runCurrent()
        val bundle = java.io.File(
            filesRoot, "cohere-transcribe/cohere-transcribe-nano-it/cohere.litertlm")
        bundle.parentFile!!.mkdirs()
        bundle.writeText("stub-bundle-bytes")
        fakePrefs._modelPath.value = bundle.absolutePath
        fakePrefs._transcriptionBackend.value = "llm"
        runCurrent()

        assertEquals(
            "str:${R.string.cohere_transcribe_name} " +
                "(str:${R.string.cohere_transcribe_nano_it_title})",
            viewModel.activeModelLabel.value,
        )
        // The same identity rides uiState.modelName (one derivation).
        assertEquals(viewModel.activeModelLabel.value, viewModel.uiState.value.modelName)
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
