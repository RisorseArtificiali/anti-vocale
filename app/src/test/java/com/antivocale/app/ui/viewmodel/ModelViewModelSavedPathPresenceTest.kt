package com.antivocale.app.ui.viewmodel

import com.antivocale.app.testing.attachBundledCatalog
import com.antivocale.app.testing.await
import com.antivocale.app.testing.awaitTimeoutMessage
import com.antivocale.app.testing.mockStrContext
import android.content.Context
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.ModelActivator
import com.antivocale.app.transcription.SherpaModelManager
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
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * TASK-1156: the saved-path presence join. A legacy install outside the
 * entry's storage dir (the pre-1.18.1 GigaAM v3 slot, files/gigaam-v3/
 * gigaam-v3, still the active backend through resolveActiveModelPath's
 * fallback arm) must reflect as installed on the card: no false Download
 * offer while the saved model path validates. The join fires ONLY on a
 * validating path (null, dangling and non-validating preferences join
 * nothing, the TASK-743 stale-preference class), Delete reclaims the
 * validated dir and the pre-swap parent, and the AC#3 decision is pinned
 * mechanically: no sweep reclaims a legacy dir the saved path no longer
 * references.
 *
 * Construction follows ModelViewModelOrphanSweepTest (real catalog through
 * the mocked AssetManager, real temp filesDir, real prefs) with the real
 * ModelActivator from ModelViewModelBundleLinkTest so the Use dispatch
 * runs the production ladder.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModelViewModelSavedPathPresenceTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private val recordsProvider = FakeExternalRecordsProvider()
    private lateinit var fakePrefs: FakePreferencesManager
    private lateinit var viewModel: ModelViewModel

    /** Real temp dir backing the mocked Context's filesDir. */
    private val filesRoot = Files.createTempDirectory("mvm-savedpath").toFile()

    private val mockContext: Context = mockStrContext(filesRoot)

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        attachBundledCatalog(mockContext)
    }

    override fun afterTeardown() {
        filesRoot.deleteRecursively()
    }

    private fun buildViewModel(savedPath: String?): ModelViewModel {
        fakePrefs = FakePreferencesManager()
        savedPath?.let { fakePrefs._sherpaModelPath(BuiltInBackendIds.GIGAAM).value = it }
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
    private fun legacyV3Dir(): File = variantDir(File(filesRoot, "gigaam-v3"), "v3")

    /** The live-storage v4 layout: files/gigaam-v4/gigaam-v4. */
    private fun v4StorageDir(): File =
        variantDir(SherpaModelManager.of(BuiltInBackendIds.GIGAAM).getModelStorageDir(mockContext), "v4")

    private fun gigaamVariants(): Set<String>? =
        viewModel.catalogStates.value[BuiltInBackendIds.GIGAAM]?.downloadedVariants

    /** TASK-1271 AC7: the observable state of the hops the presence awaits
     *  poll (the saved-path preference -> the ViewModel's re-derivation ->
     *  catalogStates), rendered for the await timeout message ONLY (the
     *  helper never evaluates this on the green path). The saved path
     *  renders relative to this test's filesRoot sandbox, so no absolute
     *  path can reach a log a public CI run keeps. */
    private fun chainState(): String = buildString {
        val savedPath = fakePrefs._sherpaModelPath(BuiltInBackendIds.GIGAAM).value
        append("savedPath=").append(sandboxRelative(savedPath))
        append('\n')
        append("provider.records=").append(recordsProvider.records.value.size).append(" records")
        append('\n')
        append("catalogStates=")
        viewModel.catalogStates.value.entries
            .joinTo(this, separator = ", ") { (id, s) -> "$id=${s.downloadedVariants}" }
        append('\n')
        append("backend=").append(fakePrefs._transcriptionBackend.value)
    }

    /** Sandbox-relative rendering of a path for the timeout message: null
     *  stays null, a path inside [filesRoot] loses the sandbox prefix, and
     *  anything outside keeps only its file name. */
    private fun sandboxRelative(path: String?): String {
        if (path == null) return "null"
        val file = File(path)
        return file.relativeToOrNull(filesRoot)?.path ?: file.name
    }

    /** TASK-1271 AC7: the class's one await shape; binding the renderer
     *  HERE means a future await cannot silently ship without the hop
     *  state. Deliberate opt-outs still call the raw [await]. */
    private suspend fun TestScope.awaitChain(
        what: String,
        budgetMs: Long = 30_000,
        predicate: suspend () -> Boolean,
    ) = await(what, budgetMs = budgetMs, state = ::chainState, predicate = predicate)

    // ---- (a) the presence join (AC#1) ----

    @Test
    fun `a saved-path legacy v3 marks the variant present and resolves the card path`() = runTest {
        val legacy = legacyV3Dir()
        viewModel = buildViewModel(legacy.absolutePath)
        awaitChain("v3 present via the saved path, no storage copy") {
            gigaamVariants() == setOf("v3")
        }
        // The card's path slot carries the legacy location (Use's stale-path
        // ladder resolves through it) instead of the null the storage scan
        // alone produced.
        assertEquals(legacy.absolutePath,
            viewModel.catalogStates.value[BuiltInBackendIds.GIGAAM]?.modelPath)
    }

    @Test
    fun `a null saved path joins nothing`() = runTest {
        legacyV3Dir()
        viewModel = buildViewModel(null)
        awaitChain("the gigaam entry state to land") {
            viewModel.catalogStates.value.containsKey(BuiltInBackendIds.GIGAAM)
        }
        assertTrue("a null preference must not mark any variant present",
            gigaamVariants()?.isEmpty() == true)
        assertNull(viewModel.catalogStates.value[BuiltInBackendIds.GIGAAM]?.modelPath)
    }

    @Test
    fun `a dangling saved path joins nothing`() = runTest {
        viewModel = buildViewModel(File(filesRoot, "gone/gigaam-v3").absolutePath)
        awaitChain("the gigaam entry state to land") {
            viewModel.catalogStates.value.containsKey(BuiltInBackendIds.GIGAAM)
        }
        assertTrue("a dangling preference must not mark any variant present",
            gigaamVariants()?.isEmpty() == true)
    }

    @Test
    fun `a non-validating saved path joins nothing`() = runTest {
        val junk = File(filesRoot, "gigaam-v3/gigaam-v3")
        junk.mkdirs()
        File(junk, "junk.txt").writeText("right name, not a model")
        viewModel = buildViewModel(junk.absolutePath)
        awaitChain("the gigaam entry state to land") {
            viewModel.catalogStates.value.containsKey(BuiltInBackendIds.GIGAAM)
        }
        assertTrue("a dir failing variant validation must not mark the variant present",
            gigaamVariants()?.isEmpty() == true)
    }

    // ---- (b) freshness: a path write re-derives the cards ----

    @Test
    fun `switching the saved path re-derives presence without a restart`() = runTest {
        val legacy = legacyV3Dir()
        val v4 = v4StorageDir()
        viewModel = buildViewModel(legacy.absolutePath)
        awaitChain("both variants present before the switch") {
            gigaamVariants() == setOf("v3", "v4")
        }
        fakePrefs._sherpaModelPath(BuiltInBackendIds.GIGAAM).value = v4.absolutePath
        awaitChain("the join reverts v3 after the switch") {
            gigaamVariants() == setOf("v4")
        }
    }

    // ---- (c) Delete reclaims the legacy layout (AC#2) ----

    @Test
    fun `deleting the legacy variant reclaims the dir, the parent and the saved path`() = runTest {
        val legacy = legacyV3Dir()
        viewModel = buildViewModel(legacy.absolutePath)
        awaitChain("v3 present via the saved path") { gigaamVariants()?.contains("v3") == true }

        viewModel.deleteModel(BuiltInBackendIds.GIGAAM, "v3")
        awaitChain("the legacy dir reclaimed") { !legacy.exists() }
        awaitChain("the pre-swap parent reclaimed") { !File(filesRoot, "gigaam-v3").exists() }
        awaitChain("the saved path cleared") {
            fakePrefs._sherpaModelPath(BuiltInBackendIds.GIGAAM).value == null
        }
        awaitChain("the card reverted") { gigaamVariants()?.isEmpty() == true }
    }

    /** TASK-1271 AC7: the presence chain, forced to expire, must show every
     *  hop's observable state in the failure itself, with the saved path
     * rendered relative to the sandbox (no absolute path in a public CI
     * log). */
    @Test
    fun `a timeout failure carries each hop's state and no absolute path`() = runTest {
        val legacy = legacyV3Dir()
        viewModel = buildViewModel(legacy.absolutePath)
        val message = awaitTimeoutMessage("a predicate that never holds", 60, ::chainState)
        assertTrue("the saved-path hop must be present and non-null: $message",
            message.contains("savedPath=") && !message.contains("savedPath=null"))
        assertTrue("the provider hop must be present: $message", message.contains("provider.records="))
        assertTrue("the catalog hop must be present: $message", message.contains("catalogStates="))
        assertTrue("the backend hop must be present: $message", message.contains("\nbackend="))
        assertTrue("the sandbox's absolute path must not leak: $message",
            !message.contains(filesRoot.absolutePath))
    }

    // ---- (d) the AC#3 recorded decision, pinned mechanically ----

    @Test
    fun `a legacy dir stranded by a later switch is not swept`() = runTest {
        val legacy = legacyV3Dir()
        val v4 = v4StorageDir()
        // Cold-start shape after the user switched: the saved path is the
        // v4 storage copy; the legacy dir keeps a validating layout no live
        // reference points at anymore.
        viewModel = buildViewModel(v4.absolutePath)
        awaitChain("v4 present via storage, v3 absent via the join") {
            gigaamVariants() == setOf("v4")
        }
        // Let the init-time orphan sweep settle: it stays storage-dir-scoped
        // by design, so the stranded pre-swap parent must survive it.
        Thread.sleep(300)
        runCurrent()
        assertTrue("the sweep must not touch a dir outside every storage dir",
            File(filesRoot, "gigaam-v3").exists())
        assertTrue(legacy.isDirectory)
    }

    // ---- (e) Use's tapped-variant affinity ----

    @Test
    fun `use on the legacy v3 card keeps v3 even with a v4 storage copy`() = runTest {
        val legacy = legacyV3Dir()
        v4StorageDir()
        viewModel = buildViewModel(legacy.absolutePath)
        awaitChain("both variants present") { gigaamVariants() == setOf("v3", "v4") }

        viewModel.useModel(BuiltInBackendIds.GIGAAM, "v3")
        // The backend write is the activation's LAST preference write, so
        // waiting on it guarantees the path resolution already ran (the
        // path pref equals the legacy location from construction here).
        awaitChain("the activation completed") {
            fakePrefs._transcriptionBackend.value == BuiltInBackendIds.GIGAAM
        }
        assertEquals("the tapped v3's saved copy wins over the v4 storage copy",
            legacy.absolutePath, fakePrefs._sherpaModelPath(BuiltInBackendIds.GIGAAM).value)
    }

    @Test
    fun `use on v4 with the saved path validating as legacy v3 resolves the v4 storage copy`() = runTest {
        val legacy = legacyV3Dir()
        val v4 = v4StorageDir()
        viewModel = buildViewModel(legacy.absolutePath)
        awaitChain("both variants present") { gigaamVariants() == setOf("v3", "v4") }

        viewModel.useModel(BuiltInBackendIds.GIGAAM, "v4")
        awaitChain("the activation completed") {
            fakePrefs._transcriptionBackend.value == BuiltInBackendIds.GIGAAM
        }
        // The negative direction of the affinity gate: a saved path that
        // validates as a DIFFERENT variant must never steer the tap, or Use
        // on v4 would silently load the legacy v3 copy.
        assertEquals("a saved path validating as another variant must not steer the tap",
            v4.absolutePath, fakePrefs._sherpaModelPath(BuiltInBackendIds.GIGAAM).value)
    }

    // ---- (f) the join must not shadow the storage scan ----

    @Test
    fun `a storage copy keeps presence when the saved path moves elsewhere`() = runTest {
        val legacy = legacyV3Dir()
        val v4 = v4StorageDir()
        val v3Storage = variantDir(
            SherpaModelManager.of(BuiltInBackendIds.GIGAAM).getModelStorageDir(mockContext), "v3")
        viewModel = buildViewModel(legacy.absolutePath)
        awaitChain("storage copies present beside the join") {
            gigaamVariants() == setOf("v3", "v4")
        }
        // The saved path dangles: presence survives through the storage scan.
        fakePrefs._sherpaModelPath(BuiltInBackendIds.GIGAAM).value = null
        awaitChain("presence survives the join turning off") {
            gigaamVariants() == setOf("v3", "v4")
        }
        assertTrue(v3Storage.isDirectory)
        assertTrue("clearing the preference must not touch the legacy dir", legacy.isDirectory)
    }
}
