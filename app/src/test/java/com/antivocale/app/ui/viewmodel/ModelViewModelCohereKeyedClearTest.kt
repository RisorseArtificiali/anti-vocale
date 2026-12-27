package com.antivocale.app.ui.viewmodel

import android.app.Application
import android.content.Context
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.PreferencesManagerImpl
import com.antivocale.app.testing.TempDataStoreRule
import com.antivocale.app.testing.attachBundledCatalog
import com.antivocale.app.testing.await
import com.antivocale.app.testing.mockStrContext
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.ModelActivator
import com.antivocale.app.transcription.SilentModelDemoter
import com.antivocale.app.transcription.staticRegistry
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1310: the CLEAR arm of the cohere keyed window closure. The
 * Byteman pin (ModelViewModelCohereKeyedPathWindowBytemanTest) proves the
 * save side: a records sweep inside saveSherpaModelPath's commit-to-cache
 * window must ride post-commit values. This witness proves the other
 * keyed write the same mechanism must cover,
 * [com.antivocale.app.data.PreferencesManagerImpl.clearSherpaModelPath]
 * (deleteModel's keyed arm clears through it when the deleted variant was
 * the saved one): a keyed CLEAR must re-derive the cohere card through
 * the path collector's cohere member, dropping the saved-path join's
 * modelPath and the variant presence it marked. On the unfixed tree no
 * combine member watches the keyed lane, so the clear fires nothing and
 * this await fails its budget (the red observed before the fix).
 *
 * The fixture sits OUTSIDE the entry's storage root like the pin's: the
 * saved-path join validates a legacy-layout dir anywhere while the
 * storage-dir scan cannot see it, so the card's modelPath and
 * downloadedVariants observe the saved-path lane ALONE and the drop after
 * the clear observes exactly that lane. The awaits ride the shared 30s
 * ceiling like the rest of the family: the first one covers the heaviest
 * step here (Robolectric boot, ViewModel construction over the real impl,
 * the combine's first emission, the disk-scanning sweep), and the
 * TASK-960 CI-load class reds tight budgets on healthy trees.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ModelViewModelCohereKeyedClearTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private val recordsProvider = FakeExternalRecordsProvider()

    @get:Rule
    val ds = TempDataStoreRule("mvm-1310-cohere-clear")

    private val prefs: PreferencesManagerImpl get() = ds.prefs
    private lateinit var viewModel: ModelViewModel

    /** The mocked Context wrapping the Robolectric app's filesDir. */
    private val mockContext: Context by lazy { mockStrContext(ds.context.filesDir) }

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        attachBundledCatalog(mockContext)
    }

    private fun buildViewModel(): ModelViewModel {
        val store = ExternalModelStore(prefs)
        val sharedDemoter = SilentModelDemoter(prefs)
        return register(ModelViewModel(
            preferencesManager = prefs,
            activeModelRepository = ActiveModelRepository(prefs, mockContext, staticRegistry(), recordsProvider),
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
            modelActivator = ModelActivator(prefs, sharedDemoter, store, staticRegistry()),
            applicationScope = applicationScope,
        ))
    }

    private fun cohereModelPath(): String? =
        viewModel.catalogStates.value[BuiltInBackendIds.COHERE_TRANSCRIBE]?.modelPath

    private fun cohereDownloaded(): Set<String> =
        viewModel.catalogStates.value[BuiltInBackendIds.COHERE_TRANSCRIBE]?.downloadedVariants ?: emptySet()

    /** A validating legacy-layout dir for one cohere variant, OUTSIDE the
     *  entry's storage root (the pin's fixture shape: the join validates
     *  it, the storage scan cannot see it). */
    private fun legacyCohereDir(): File {
        val variant = com.antivocale.app.data.catalog.BundledCatalog
            .byId(BuiltInBackendIds.COHERE_TRANSCRIBE)!!.variants.first { it.name == "nano-en" }
        val dir = File(ds.context.filesDir, "legacy-1310/${variant.dirName}")
        dir.mkdirs()
        File(dir, variant.files.first().name).writeText("1310 cohere clear fixture bytes")
        return dir
    }

    @Test
    fun `a keyed clear re-derives the cohere card through the path collector`() = runTest {
        val dir = legacyCohereDir()
        prefs.saveSherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE, dir.absolutePath)
        viewModel = buildViewModel()
        await("the cohere card shows the seeded dir") {
            cohereModelPath() == dir.absolutePath && "nano-en" in cohereDownloaded()
        }
        // The Delete arm's shape: the keyed lane cleared while no storage
        // copy and no linked record exist, so the card's only source for
        // the join was the cleared preference.
        prefs.clearSherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE)
        await("the card drops the saved-path join after the clear") {
            cohereModelPath() == null && "nano-en" !in cohereDownloaded()
        }
    }
}
