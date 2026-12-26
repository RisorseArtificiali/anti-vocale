package com.antivocale.app.ui.viewmodel

import com.antivocale.app.byteman.BytemanSandboxRunner
import com.antivocale.app.testing.attachBundledCatalog
import com.antivocale.app.testing.await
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TASK-1271 SavedPathPresence: the deterministic proof of the lost-update
 * class the 2026-12-25 22:56 firing showed (savedPath already switched,
 * nothing blocked, presence never re-derived). Three sweepers publish the
 * catalog entries unordered: the path collector (fresh post-commit values)
 * and the fallback sweepers whose saved-path input is a live read at
 * iteration time (the init refresh, the records collector, and the public
 * [ModelViewModel.refreshCatalogEntries] entry this pin drives). A fallback
 * sweep that reads the OLD path before a switch and publishes after the
 * path collector's fresh publication overwrites it with stale presence, and
 * the write itself never re-fires (one emission per write), so the stale
 * result is terminal.
 *
 * The rule in rules.btm parks the straggler at ENTRY of savedPathInfo: that
 * is strictly after refreshCatalogEntry resolved the pre-write path and
 * strictly before the per-entry publication, so the parked sweep is
 * guaranteed to hold the stale input in hand (the marker it sets before
 * waiting is the rule-health signal, the TASK-387 trap-2 pattern). The pin
 * then writes the new path, waits for the fresh re-derivation, waits out
 * the rule's self-release, and asserts the fresh result survived.
 *
 * [BytemanSandboxRunner] because the hook class is Robolectric-sandboxed;
 * the rule is property-gated and one-shot, inert outside this test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(BytemanSandboxRunner::class)
class ModelViewModelSavedPathStragglerBytemanTest : ViewModelTeardownTest() {

    private companion object {
        /** Mirrors the rule's waitFor bound in rules.btm (one number lives
         *  there); the settle deadline must stay above it. */
        const val PARK_MS = 5_000L
        const val ARM_PROPERTY = "byteman.1271.straggler"
        const val HELD_PROPERTY = "byteman.1271.straggler.held"
        const val ARM2_PROPERTY = "byteman.1271.straggler2"
        const val HELD2_PROPERTY = "byteman.1271.straggler2.held"
    }

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private val recordsProvider = FakeExternalRecordsProvider()
    private lateinit var fakePrefs: FakePreferencesManager
    private lateinit var viewModel: ModelViewModel

    /** Real temp dir backing the mocked Context's filesDir. */
    private val filesRoot = Files.createTempDirectory("mvm-straggler").toFile()

    private val mockContext: Context = mockStrContext(filesRoot)

    @Before
    fun setup() {
        assumeTrue(System.getProperty("byteman.agent") == "true")
        Dispatchers.setMain(testDispatcher)
        attachBundledCatalog(mockContext)
        System.clearProperty(HELD_PROPERTY)
        System.clearProperty(HELD2_PROPERTY)
        assertRuleParksMatchParkMs()
    }

    /** The settle deadlines ride on [PARK_MS] matching the rules' waitFor
     *  bounds; a drifted bound would resume the straggler after the
     *  deadline and green the pin vacuously, so the drift itself fails
     *  the test instead of waiting to matter. The read goes through the
     *  ONE repo-file locator, on the SOURCE file the agent scripts from
     *  (TASK-1271 AC8 review: the processed classpath copy can go stale),
     *  and rides Dispatchers.IO (the @Before runs on the test Main
     *  thread). */
    private fun assertRuleParksMatchParkMs() {
        val rules = runBlocking {
            withContext(Dispatchers.IO) {
                com.antivocale.app.testing.RepoFiles.readText("src/test/resources/byteman/rules.btm")
            }
        }
        for (key in listOf("byteman.1271.straggler.hold", "byteman.1271.straggler2.hold")) {
            val bound = Regex("""waitFor\("$key",\s*(\d+)\)""").find(rules)
                ?: throw AssertionError("no waitFor bound for $key in rules.btm")
            assertEquals("rules.btm park bound drifted from PARK_MS for $key",
                PARK_MS, bound.groupValues[1].toLong())
        }
    }

    @After
    fun disarmRule() {
        System.clearProperty(ARM_PROPERTY)
        System.clearProperty(HELD_PROPERTY)
        System.clearProperty(ARM2_PROPERTY)
        System.clearProperty(HELD2_PROPERTY)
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

    /** The two hops this pin's failure must name: the saved-path preference
     *  and the catalog state, sandbox-relative (the AC7 content contract). */
    private fun chainState(): String {
        val savedPath = fakePrefs._sherpaModelPath(BuiltInBackendIds.GIGAAM).value
        val shown = savedPath?.let { path ->
            File(path).relativeToOrNull(filesRoot)?.path ?: File(path).name
        } ?: "null"
        return "savedPath=$shown, gigaam=${gigaamVariants()}"
    }

    private suspend fun TestScope.awaitChain(
        what: String,
        predicate: suspend () -> Boolean,
    ) = await(what, state = ::chainState, predicate = predicate)

    /** The pins only discriminate while the straggler is parked: if the
     *  fresh join landed after the park self-released (a loaded host can
     *  stretch it), the stale-then-fresh order would pass a broken gate
     *  vacuously, so the inversion itself fails the test. The 250ms slack
     *  covers the awaits' 20ms poll granularity on both timestamps. */
    private fun assertFreshJoinLandedInsideThePark(parkedAt: Long) {
        val freshAt = System.currentTimeMillis()
        assertTrue(
            "timing inversion: the fresh join took ${freshAt - parkedAt}ms, " +
                "past the ${PARK_MS}ms park, so this run discriminated nothing",
            freshAt - parkedAt < PARK_MS + 250)
    }

    @Test
    fun `a stale fallback sweep cannot overwrite the fresh presence re-derivation`() = runTest {
        val legacy = legacyV3Dir()
        val v4 = v4StorageDir()
        viewModel = buildViewModel(legacy.absolutePath)
        awaitChain("both variants present before the switch") {
            gigaamVariants() == setOf("v3", "v4")
        }

        // Arm late (only this test holds the property) and create the
        // straggler through the PUBLIC refresh entry: the same fallback
        // shape as the init and records sweeps, with the live saved-path
        // read at iteration time.
        System.setProperty(ARM_PROPERTY, "true")
        viewModel.refreshCatalogEntries()
        // Rule health: the marker is set before the wait, and it can only
        // be set from savedPathInfo's entry with the v3 path in hand, i.e.
        // AFTER the sweep resolved the pre-write path.
        awaitChain("the straggler parked holding the stale path") {
            System.getProperty(HELD_PROPERTY) != null
        }
        val parkedAt = System.currentTimeMillis()

        fakePrefs._sherpaModelPath(BuiltInBackendIds.GIGAAM).value = v4.absolutePath
        awaitChain("the join reverts v3 after the switch") {
            gigaamVariants() == setOf("v4")
        }
        assertFreshJoinLandedInsideThePark(parkedAt)

        // Let the parked straggler resume (the rule self-releases after
        // PARK_MS) and finish its publication; a deadline loop, bounded,
        // failing fast the moment the stale state lands.
        val deadline = System.currentTimeMillis() + PARK_MS + 1_500
        while (gigaamVariants() == setOf("v4") && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
            runCurrent()
        }
        assertEquals("a stale fallback sweep must not overwrite the fresh join",
            setOf("v4"), gigaamVariants())
    }

    /** The coordinator's post-gate window: the sweep epoch check and the
     *  catalogStates CAS must be ONE critical section. The rule parks the
     *  stale sweep's gigaam publication at ENTRY of updateEntry, i.e.
     *  after a check-then-act gate would already have passed and before
     *  the map write; the fresh sweep publishes underneath, and the parked
     *  sweep's own publication must then decline instead of overwriting. */
    @Test
    fun `a stale publication that already passed the gate cannot overwrite the fresh join`() = runTest {
        val legacy = legacyV3Dir()
        val v4 = v4StorageDir()
        viewModel = buildViewModel(legacy.absolutePath)
        awaitChain("both variants present before the switch") {
            gigaamVariants() == setOf("v3", "v4")
        }

        System.setProperty(ARM2_PROPERTY, "true")
        viewModel.refreshCatalogEntries()
        // Rule health: the marker means the straggler's gigaam publication
        // was entered (post-gate under a check-then-act gate, pre-write
        // under the in-CAS gate) and is parked.
        awaitChain("the straggler parked at its publication") {
            System.getProperty(HELD2_PROPERTY) != null
        }
        val parkedAt = System.currentTimeMillis()

        fakePrefs._sherpaModelPath(BuiltInBackendIds.GIGAAM).value = v4.absolutePath
        awaitChain("the join reverts v3 after the switch") {
            gigaamVariants() == setOf("v4")
        }
        assertFreshJoinLandedInsideThePark(parkedAt)

        // Let the parked publication resume (the rule self-releases after
        // PARK_MS) and finish; fail fast the moment the stale state lands.
        val deadline = System.currentTimeMillis() + PARK_MS + 1_500
        while (gigaamVariants() == setOf("v4") && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
            runCurrent()
        }
        assertEquals("a post-gate stale publication must not overwrite the fresh join",
            setOf("v4"), gigaamVariants())
    }
}
