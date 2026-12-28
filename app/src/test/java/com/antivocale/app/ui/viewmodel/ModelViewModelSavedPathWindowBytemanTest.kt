package com.antivocale.app.ui.viewmodel

import android.app.Application
import android.content.Context
import com.antivocale.app.byteman.BytemanSandboxRunner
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
import com.antivocale.app.transcription.SherpaModelManager
import com.antivocale.app.transcription.SilentModelDemoter
import com.antivocale.app.transcription.staticRegistry
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * TASK-1298 SavedPathWindow, in the TASK-1322 structural form (coordinator
 * directive 00:21). History: this pin opened the REAL
 * PreferencesManagerImpl save-path write's commit-to-cache window with a
 * Byteman park and proved, through a records sweep fired inside the held
 * window, that the sweep-epoch gate made every in-window publication ride
 * post-commit values (the behavioral proof; see the TASK-1298 notes and
 * git history). TASK-1322 closed the window at its cause: the cache
 * refresh now rides inside the edit's transform, so the parked proof
 * became dead code on the fixed tree and was REMOVED.
 *
 * The standing proof is structural, in the canary + window-silent form
 * whose mechanics and rationale live canonically in
 * PreferencesManagerWriteTimeCacheWindowBytemanTest's KDoc and in the
 * rules.btm header: the canary must fire so a dead agent or dead rule
 * text fails loudly, and the window flag must stay silent. This class
 * keeps its own property constants, the repo's self-contained-pin
 * convention. The write's landing is still observed through the gigaam
 * card (the lane this task originally pinned), and each run prints a
 * [byteman-branch] marker with the observed canary/window states for the
 * XML audit. [BytemanSandboxRunner] because the hook classes are
 * Robolectric-sandboxed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(BytemanSandboxRunner::class)
@Config(application = Application::class)
class ModelViewModelSavedPathWindowBytemanTest : ViewModelTeardownTest() {

    private companion object {
        const val CANARY_ARM = "byteman.1322.canary"
        const val CANARY_HIT = "byteman.1322.canary.hit"
        const val SAVE_WINDOW_ARM = "byteman.1322.window.save"
        const val SAVE_WINDOW_HIT = "byteman.1322.window.save.hit"
    }

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private val recordsProvider = FakeExternalRecordsProvider()

    @get:Rule
    val ds = TempDataStoreRule("mvm-1298-window")

    private val prefs: PreferencesManagerImpl get() = ds.prefs
    private lateinit var viewModel: ModelViewModel

    /** The mocked Context wrapping the Robolectric app's filesDir. */
    private val mockContext: Context by lazy { mockStrContext(ds.context.filesDir) }

    @Before
    fun setup() {
        assumeTrue(System.getProperty("byteman.agent") == "true")
        Dispatchers.setMain(testDispatcher)
        attachBundledCatalog(mockContext)
        clearRuleProperties()
    }

    /** A red mid-test exit must not leave the arms or the one-shot hits
     *  set for the next byteman class in the same JVM. */
    @After
    fun disarmRules() = clearRuleProperties()

    private fun clearRuleProperties() {
        System.clearProperty(CANARY_ARM)
        System.clearProperty(CANARY_HIT)
        System.clearProperty(SAVE_WINDOW_ARM)
        System.clearProperty(SAVE_WINDOW_HIT)
    }

    private fun fired(hit: String?) = if (hit != null) "engaged" else "silent"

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

    /** A validating variant dir (complete real-catalog file set) under [parent]. */
    private fun variantDir(parent: File, variantName: String): File {
        val variant = com.antivocale.app.data.catalog.BundledCatalog
            .byId(BuiltInBackendIds.GIGAAM)!!.variant(variantName)!!
        val dir = File(parent, variant.dirName)
        dir.mkdirs()
        // Non-empty bodies: ONNX completeness rejects zero-length files.
        variant.files.forEach { File(dir, it.name).writeText("fixture-bytes") }
        return dir
    }

    /** The pre-swap v3 layout: files/gigaam-v3/gigaam-v3. */
    private fun legacyV3Dir(): File = variantDir(File(ds.context.filesDir, "gigaam-v3"), "v3")

    /** The live-storage v4 layout: files/gigaam-v4/gigaam-v4. */
    private fun v4StorageDir(): File =
        variantDir(SherpaModelManager.of(BuiltInBackendIds.GIGAAM).getModelStorageDir(mockContext), "v4")

    private fun gigaamVariants(): Set<String>? =
        viewModel.catalogStates.value[BuiltInBackendIds.GIGAAM]?.downloadedVariants

    /** The hops a convergence-await failure must name (the catalog
     *  states); the content contract for public CI logs keeps the paths
     *  out. */
    private fun chainState(): String = buildString {
        append("catalogStates=")
        viewModel.catalogStates.value.entries
            .joinTo(this, separator = ", ") { (id, s) -> "$id=${s.downloadedVariants}" }
    }

    private suspend fun TestScope.awaitChain(
        what: String,
        predicate: suspend () -> Boolean,
    ) = await(what, state = ::chainState, predicate = predicate)

    @Test
    fun `the saved-path writer carries no edit-then-cache window`() = runTest {
        val legacy = legacyV3Dir()
        val v4 = v4StorageDir()
        // Seed the pre-write state through the REAL write path (DataStore
        // and cache agree on v3 before anything is armed). A direct
        // suspend call: the DataStore edit runs on the store's own IO
        // scope and resumes this body, like every real-IO read in these
        // suites.
        prefs.saveSherpaModelPath(BuiltInBackendIds.GIGAAM, legacy.absolutePath)
        viewModel = buildViewModel()
        awaitChain("both variants present before the switch") {
            gigaamVariants() == setOf("v3", "v4")
        }

        System.setProperty(CANARY_ARM, "true")
        System.setProperty(SAVE_WINDOW_ARM, "true")
        prefs.saveSherpaModelPath(BuiltInBackendIds.GIGAAM, v4.absolutePath)

        println("[byteman-branch] 1298-window canary=${fired(System.getProperty(CANARY_HIT))}" +
            " window=${fired(System.getProperty(SAVE_WINDOW_HIT))}")
        assertTrue(
            "the canary rule did not fire on the writer's edit invoke: the agent or the " +
                "rule text is dead, so this run proves nothing about the window",
            System.getProperty(CANARY_HIT) != null)
        assertNull(
            "the edit-then-cache window is back in saveSherpaModelPath's frame: the cache " +
                "update left the edit's transform and the saved-path lane's one-shot reads " +
                "between the commit and the update serve the pre-write path again",
            System.getProperty(SAVE_WINDOW_HIT))

        // The lane this task originally pinned still lands the write.
        awaitChain("the switch landed after the arm") {
            gigaamVariants() == setOf("v4")
        }
    }
}
