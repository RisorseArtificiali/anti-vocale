package com.antivocale.app.ui.viewmodel

import com.antivocale.app.testing.attachBundledCatalog
import com.antivocale.app.testing.await
import com.antivocale.app.testing.awaitProgressDeliveryVerified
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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * A variant directory under [root] carrying the REAL catalog bundle file
 * name, the layout DownloadState.Complete(modelDir) delivers, placed under
 * the entry's STORAGE ROOT (filesDir/<storageDir ?: id>, filesDir/models
 * for the llm entry): exactly where the sweeps look
 * (refreshCatalogEntry's downloader probe, refreshGemmaEntry), so a sweep
 * born from the completion's own path write re-derives the card WITH the
 * variant instead of dropping it (the TASK-1301 reopen: the flat
 * filesDir/<dirName> placement made every post-completion sweep rewrite
 * downloadedVariants empty, and the completion await passed only when its
 * poll won that race). The null fallback mirrors the DOWNLOADER lane
 * (CatalogModelDownloader's ?: entry.id); the ViewModel-side gemma probes
 * fall back to ?: "models" instead, so only entries that pin storageDir in
 * the catalog (both this helper's callers do) are safe here. Top-level and
 * internal so the TASK-1301 Byteman pin builds the SAME fixture: the pin's
 * red/green rides this placement, and the two cannot drift.
 */
internal fun completedVariantDir(
    root: File,
    entryId: String,
    variantName: String,
    withBundle: Boolean = true,
): File {
    val entry = com.antivocale.app.data.catalog.BundledCatalog.byId(entryId)!!
    val variant = entry.variant(variantName)!!
    val dir = File(File(root, entry.storageDir ?: entryId), variant.dirName)
    dir.mkdirs()
    if (withBundle) {
        variant.files.forEach { File(dir, it.name).writeText("fixture-bundle") }
    }
    return dir
}

/** Emits exactly as the service's download arm does at completion.
 *  Top-level and internal so the TASK-1301 order pin drives the same
 *  emission seam this class does. */
internal fun emitCompletion(entryId: String, variantName: String, dir: File) {
    ExtractionService.emitProgressForTest(
        ExtractionService.ExtractionProgress(
            modelKey = entryId,
            variant = variantName,
            downloadState = DownloadState.Complete(dir),
            isRevisionUpdate = false))
}

/** TASK-1371: the completion-path family's ONE proved emission seam: the
 *  delivery proof runs before [emitCompletion], so a completion test
 *  cannot forget it and re-open the replay=0 flake class through the very
 *  seam built to make forgetting impossible. The raw [emitCompletion]
 *  stays for the Byteman order pin, whose proof must precede the marker
 *  properties arming its rules (a sequencing constraint this seam must
 *  not own). */
internal suspend fun TestScope.emitCompletionProved(
    viewModel: ModelViewModel,
    entryId: String,
    variantName: String,
    dir: File,
) {
    awaitProgressDeliveryVerified(viewModel, entryId, variantName)
    emitCompletion(entryId, variantName, dir)
}

/** Awaits the completion's arrival on the card. The completion's
 *  resolve+write rides a viewModelScope(Dispatchers.IO) launch: the
 *  callers await its effect on real time (the shared await helper's
 *  documented IO-dispatcher purpose). Since the TASK-1301 storage-root
 *  placement, the init sweep's disk derivation already supplies the
 *  variant, so in the guarded tests this await converges on sweep-derived
 *  state too; the completion ARM itself stays gated by each test's
 *  preference-write await (or the completionArmsForTest counter). Shared
 *  with the TASK-1301 order pin so the awaited predicate cannot drift. */
internal suspend fun TestScope.awaitCompletionProcessed(
    viewModel: ModelViewModel,
    entryId: String,
    variantName: String,
    state: (suspend () -> String)? = null,
) {
    await("the completion state to land on the entry", state = state) {
        viewModel.catalogStates.value[entryId]?.downloadedVariants?.contains(variantName) == true
    }
}

/** The ONE construction site of the completion-path harness (17 constructor
 *  args over the fake prefs), shared with the TASK-1301 order pin so the
 *  wiring cannot drift between the guarded tests and the pin that forces
 *  their interleaving. */
internal fun downloadCompletionPathViewModel(
    preferencesManager: FakePreferencesManager,
    ctx: Context,
    recordsProvider: FakeExternalRecordsProvider,
    applicationScope: CoroutineScope,
): ModelViewModel {
    val store = ExternalModelStore(preferencesManager)
    val sharedDemoter = SilentModelDemoter(preferencesManager)
    return ModelViewModel(
        preferencesManager = preferencesManager,
        activeModelRepository = ActiveModelRepository(preferencesManager, ctx, staticRegistry(), recordsProvider),
        tokenManager = mockk(relaxed = true),
        backendManager = mockk(relaxed = true),
        llmManager = mockk(relaxed = true),
        shareTargetManager = mockk(relaxed = true),
        shareShortcutManager = mockk(relaxed = true),
        ctx = ctx,
        backendRegistry = staticRegistry(),
        externalModelStore = store,
        recordsProvider = recordsProvider,
        externalModelImporter = mockk(relaxed = true),
        litertLmUrlImporter = mockk(relaxed = true),
        externalCatalogRepository = mockk(relaxed = true),
        silentModelDemoter = sharedDemoter,
        modelActivator = ModelActivator(preferencesManager, sharedDemoter, store, staticRegistry()),
        applicationScope = applicationScope,
    )
}

/**
 * TASK-1241/TASK-1164 slice 2: the download-completion arm's write. The
 * shared completion handler receives DownloadState.Complete(modelDir): the
 * variant DIRECTORY. The GEMMA entry's generic model-path preference is a
 * FILE path (LlmManager's size gate reads it directly, and a directory
 * answers 4096 bytes, the "model file is empty or truncated" crash the
 * emulator reproduced), so the llm arm must resolve the directory to its
 * bundle FILE through the shared [LlmTranscriptionBackend.litertlmBundleIn]
 * walk before saving, and a completion that finds no bundle must write
 * NOTHING. The Cohere entry rides the KEYED family instead (slice 2: one
 * identity), storing the directory like every other catalog entry and
 * leaving the generic lane to the Gemma selection that owns it.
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

    private fun buildViewModel(): ModelViewModel {
        fakePrefs = FakePreferencesManager()
        // The "another llm model is active" seed: a showing model name, so
        // the completion arm's own write is observable (auto-select closed).
        fakePrefs._modelPath.value = activeFile.absolutePath
        fakePrefs._transcriptionBackend.value = LlmTranscriptionBackend.BACKEND_ID
        return register(downloadCompletionPathViewModel(
            preferencesManager = fakePrefs,
            ctx = mockContext,
            recordsProvider = recordsProvider,
            applicationScope = applicationScope,
        ))
    }

    @Test
    fun `a cohere completion stores the keyed variant directory and leaves the gemma lane alone`() = runTest {
        // TASK-1164 slice 2: the cohere entry rides the keyed family like
        // every other catalog entry (one identity: the directory IS the
        // saved path its card, load and share alias consume). The seeded
        // active file is a GEMMA selection: it must survive the cohere
        // completion, the "a Gemma selection survives a Cohere selection"
        // premise, completion side.
        val dir = completedVariantDir(filesRoot, BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-de")
        viewModel = buildViewModel()
        await("the active model name to show") {
            viewModel.uiState.value.modelName.isNotBlank()
        }
        emitCompletionProved(viewModel, BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-de", dir)
        awaitCompletionProcessed(viewModel, BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-de")
        await("the completion write to land") {
            fakePrefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value == dir.absolutePath
        }
        assertEquals(dir.absolutePath,
            fakePrefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value)
        assertEquals("the generic lane keeps the gemma selection",
            activeFile.absolutePath, fakePrefs._modelPath.value)
    }

    @Test
    fun `a gemma completion stores the bundle file while another model is active`() = runTest {
        val dir = completedVariantDir(filesRoot, LlmTranscriptionBackend.BACKEND_ID, "gemma-4-e2b")
        val bundle = LlmTranscriptionBackend.litertlmBundleIn(dir)!!
        viewModel = buildViewModel()
        await("the active model name to show") {
            viewModel.uiState.value.modelName.isNotBlank()
        }
        emitCompletionProved(viewModel, LlmTranscriptionBackend.BACKEND_ID, "gemma-4-e2b", dir)
        awaitCompletionProcessed(viewModel, LlmTranscriptionBackend.BACKEND_ID, "gemma-4-e2b")
        await("the completion write to land") {
            fakePrefs._modelPath.value == bundle.absolutePath
        }
        assertEquals(bundle.absolutePath, fakePrefs._modelPath.value)
    }

    @Test
    fun `a gemma completion whose directory holds no bundle writes nothing`() = runTest {
        // The no-bundle guard is the GEMMA arm's alone since TASK-1164
        // slice 2 (the keyed family stores the directory the downloader
        // validated): the generic FILE preference must never receive a
        // value the engine's size gate cannot read.
        val dir = completedVariantDir(filesRoot, LlmTranscriptionBackend.BACKEND_ID, "gemma-4-e2b", withBundle = false)
        viewModel = buildViewModel()
        await("the active model name to show") {
            viewModel.uiState.value.modelName.isNotBlank()
        }
        val armsBefore = ModelViewModel.completionArmsForTest.get()
        emitCompletionProved(viewModel, LlmTranscriptionBackend.BACKEND_ID, "gemma-4-e2b", dir)
        awaitCompletionProcessed(viewModel, LlmTranscriptionBackend.BACKEND_ID, "gemma-4-e2b")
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

    /**
     * TASK-1409 B2 (review residual 2): the download IS the user's explicit
     * choice of this pack, so an armed healed-path drift tell is spent at
     * completion. Without the clear, a takeover that armed the flag while
     * the chosen pack was broken kept stamping "switched to another
     * installed copy" on the FIRST row after the user re-downloaded the
     * chosen pack, a note decoding on exactly the pack they asked for.
     */
    @Test
    fun `a completion spends any armed healed-path drift tell`() = runTest {
        val dir = completedVariantDir(filesRoot, BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-de")
        viewModel = buildViewModel()
        await("the active model name to show") {
            viewModel.uiState.value.modelName.isNotBlank()
        }
        fakePrefs._healedPathDrift.value = setOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        val armsBefore = ModelViewModel.completionArmsForTest.get()
        emitCompletionProved(viewModel, BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-de", dir)
        awaitCompletionProcessed(viewModel, BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-de")
        // The clear rides the SAME IO arm as the save (the counter bumps
        // after both), so the await is deterministic.
        await("the completion arm to finish") {
            ModelViewModel.completionArmsForTest.get() > armsBefore
        }
        assertEquals("the drift tell is spent by the explicit download",
            emptySet<String>(), fakePrefs._healedPathDrift.value)
    }
}
