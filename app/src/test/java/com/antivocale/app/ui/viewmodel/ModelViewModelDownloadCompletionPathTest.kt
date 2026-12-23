package com.antivocale.app.ui.viewmodel

import com.antivocale.app.testing.attachBundledCatalog
import com.antivocale.app.testing.await
import com.antivocale.app.testing.mockStrContext
import android.content.Context
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.download.DownloadState
import com.antivocale.app.service.ExtractionService
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.LlmTranscriptionBackend
import com.antivocale.app.transcription.ModelActivator
import com.antivocale.app.transcription.SilentModelDemoter
import com.antivocale.app.transcription.staticRegistry
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * TASK-1241: the download-completion arm's llm/cohere write. The shared
 * completion handler receives DownloadState.Complete(modelDir): the
 * variant DIRECTORY. The generic model-path preference is a FILE path
 * (LlmManager's size gate reads it directly, and a directory answers 4096
 * bytes, the "model file is empty or truncated" crash the emulator
 * reproduced), so the completion arm must resolve the directory to its
 * bundle FILE through the shared [LlmTranscriptionBackend.litertlmBundleIn]
 * walk before saving, and a completion that finds no bundle must write
 * NOTHING.
 *
 * AC6 decision, pinned here: a finished download MAY replace the lane's
 * saved path while another llm/cohere model is active (the pre-existing
 * TASK-365 contract, the sherpa arm's keyed twin: the latest completed
 * download is the lane's model, and the auto-select gate keeps the
 * VISIBLE active model unchanged), but the replacement must be a loadable
 * file. Every test here runs with a model name showing (the auto-select
 * gate closed), so the observed write is the completion arm's own.
 *
 * Construction follows ModelViewModelSavedPathPresenceTest (real catalog
 * through the mocked AssetManager, real temp filesDir, real prefs).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModelViewModelDownloadCompletionPathTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private val recordsProvider = FakeExternalRecordsProvider()
    private lateinit var fakePrefs: FakePreferencesManager
    private lateinit var viewModel: ModelViewModel

    /** Real temp dir backing the mocked Context's filesDir. */
    private val filesRoot = Files.createTempDirectory("mvm-completion").toFile()

    private val mockContext: Context = mockStrContext(filesRoot)

    /** The seeded ACTIVE model (another variant of the family): a plain file. */
    private val activeFile = File(filesRoot, "active-model.litertlm")

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        attachBundledCatalog(mockContext)
        activeFile.writeText("active-bundle-fixture")
    }

    override fun afterTeardown() {
        filesRoot.deleteRecursively()
    }

    /**
     * A variant directory under filesRoot carrying the REAL catalog bundle
     * file name, the layout DownloadState.Complete(modelDir) delivers.
     */
    private fun completedVariantDir(entryId: String, variantName: String, withBundle: Boolean = true): File {
        val variant = com.antivocale.app.data.catalog.BundledCatalog
            .byId(entryId)!!.variant(variantName)!!
        val dir = File(filesRoot, variant.dirName)
        dir.mkdirs()
        if (withBundle) {
            variant.files.forEach { File(dir, it.name).writeText("fixture-bundle") }
        }
        return dir
    }

    private fun buildViewModel(): ModelViewModel {
        fakePrefs = FakePreferencesManager()
        // The "another llm model is active" seed: a showing model name, so
        // the completion arm's own write is observable (auto-select closed).
        fakePrefs._modelPath.value = activeFile.absolutePath
        fakePrefs._transcriptionBackend.value = LlmTranscriptionBackend.BACKEND_ID
        val store = ExternalModelStore(fakePrefs)
        val sharedDemoter = SilentModelDemoter(fakePrefs)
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
            externalModelStore = store,
            recordsProvider = recordsProvider,
            externalModelImporter = mockk(relaxed = true),
            litertLmUrlImporter = mockk(relaxed = true),
            externalCatalogRepository = mockk(relaxed = true),
            silentModelDemoter = sharedDemoter,
            modelActivator = ModelActivator(fakePrefs, sharedDemoter, store, staticRegistry()),
            applicationScope = applicationScope,
        ))
    }

    /** Emits exactly as the service's download arm does at completion. */
    private fun emitCompletion(entryId: String, variantName: String, dir: File) {
        ExtractionService.emitProgressForTest(
            ExtractionService.ExtractionProgress(
                modelKey = entryId,
                variant = variantName,
                downloadState = DownloadState.Complete(dir)))
    }

    private suspend fun kotlinx.coroutines.test.TestScope.awaitCompletionProcessed(
        entryId: String,
        variantName: String,
    ) {
        await("the completion state to land on the entry") {
            viewModel.catalogStates.value[entryId]?.downloadedVariants?.contains(variantName) == true
        }
        // The completion's resolve+write rides a viewModelScope(Dispatchers.IO)
        // launch: the callers below await its effect on real time (the
        // shared await helper's documented IO-dispatcher purpose).
    }

    @Test
    fun `a cohere completion stores the bundle file, never the variant directory`() = runTest {
        val dir = completedVariantDir(BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-de")
        val bundle = LlmTranscriptionBackend.litertlmBundleIn(dir)!!
        viewModel = buildViewModel()
        await("the active model name to show") {
            viewModel.uiState.value.modelName.isNotBlank()
        }
        emitCompletion(BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-de", dir)
        awaitCompletionProcessed(BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-de")
        await("the completion write to land") {
            fakePrefs._modelPath.value == bundle.absolutePath
        }
        assertEquals(bundle.absolutePath, fakePrefs._modelPath.value)
    }

    @Test
    fun `a gemma completion stores the bundle file while another model is active`() = runTest {
        val dir = completedVariantDir(LlmTranscriptionBackend.BACKEND_ID, "gemma-4-e2b")
        val bundle = LlmTranscriptionBackend.litertlmBundleIn(dir)!!
        viewModel = buildViewModel()
        await("the active model name to show") {
            viewModel.uiState.value.modelName.isNotBlank()
        }
        emitCompletion(LlmTranscriptionBackend.BACKEND_ID, "gemma-4-e2b", dir)
        awaitCompletionProcessed(LlmTranscriptionBackend.BACKEND_ID, "gemma-4-e2b")
        await("the completion write to land") {
            fakePrefs._modelPath.value == bundle.absolutePath
        }
        assertEquals(bundle.absolutePath, fakePrefs._modelPath.value)
    }

    @Test
    fun `a completion whose directory holds no bundle writes nothing`() = runTest {
        val dir = completedVariantDir(BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-fr", withBundle = false)
        viewModel = buildViewModel()
        await("the active model name to show") {
            viewModel.uiState.value.modelName.isNotBlank()
        }
        val armsBefore = ModelViewModel.completionArmsForTest.get()
        emitCompletion(BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-fr", dir)
        awaitCompletionProcessed(BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-fr")
        // Await the completion arm's OWN finish signal (both branches bump
        // it), then hold the line: a bundle-less completion must write
        // NOTHING. The counter makes the no-write assertion deterministic
        // instead of a timed window that can expire before the arm runs.
        await("the completion arm to finish") {
            ModelViewModel.completionArmsForTest.get() > armsBefore
        }
        assertEquals("the seeded active file must survive a bundle-less completion",
            activeFile.absolutePath, fakePrefs._modelPath.value)
    }
}
