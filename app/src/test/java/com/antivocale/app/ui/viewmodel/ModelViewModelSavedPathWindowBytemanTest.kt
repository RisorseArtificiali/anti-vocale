package com.antivocale.app.ui.viewmodel

import android.app.Application
import android.content.Context
import com.antivocale.app.byteman.BytemanSandboxRunner
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelSource
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.data.PreferencesManagerImpl
import com.antivocale.app.testing.RepoFiles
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * TASK-1298 SavedPathWindow: the deterministic proof of the commit-to-cache
 * residual the TASK-1271 sweep-epoch KDoc named. The REAL
 * PreferencesManagerImpl commits a saved-path write in two steps: the
 * DataStore edit (whose emission fires the path collector's fresh sweep
 * immediately) and, one resumption later, the in-memory cache update that
 * [ModelViewModel.refreshCatalogEntry]'s fallback read serves through the
 * flow's onStart seed. A records-triggered sweep that starts inside that
 * window carries the YOUNGER start epoch (it started after the fresh
 * publication) while its per-entry fallback read still returns the
 * PRE-WRITE cached path, so its publication passes the in-CAS epoch gate
 * and pins pre-write presence terminally (the write never re-fires: one
 * emission per write, distinctUntilChanged on both ends).
 *
 * The fake cannot show this window (its write is one atomic StateFlow
 * assignment: DataStore and cache are the same storage), so the pin runs
 * the real impl over [TempDataStoreRule]'s temp DataStore, the
 * ModelViewModelUseModelPersistenceTest harness, and opens the production
 * window with the rules.btm park at INVOKE of the cache update inside
 * saveSherpaModelPath: the writer is held strictly after the commit and
 * strictly before the cache write. The pin then waits for the fresh
 * publication (proving the fresh sweep's epoch is already the watermark),
 * fires the records mutation inside the still-open window, waits out the
 * park, and asserts the fresh presence survived. Red on the unfixed tree:
 * the records sweep reads the pre-write cache through the fallback and
 * re-pins the legacy variant. The park bound (8s) outlasts the records
 * sweep's ride to the entry by orders of magnitude; the held marker set
 * before the wait is the rule-health signal (the TASK-387 pattern), and
 * [BytemanSandboxRunner] because the hook classes are Robolectric-sandboxed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(BytemanSandboxRunner::class)
@Config(application = Application::class)
class ModelViewModelSavedPathWindowBytemanTest : ViewModelTeardownTest() {

    private companion object {
        /** Mirrors the rule's waitFor bound in rules.btm (one number lives
         *  there); the writer-release wait and the drift guard below read it. */
        const val PARK_MS = 8_000L
        const val ARM_PROPERTY = "byteman.1298.writer"
        const val HELD_PROPERTY = "byteman.1298.writer.held"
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

    /** The saved-path flow's latest emission, mirrored on a real collector
     *  so the chain state below reads it synchronously (a suspend read here
     *  would ride the test scheduler's virtual clock and expire the await
     *  state render instantly; the TASK-1271 state-render lesson). */
    @Volatile
    private var observedSavedPath: String? = null

    @Before
    fun setup() {
        assumeTrue(System.getProperty("byteman.agent") == "true")
        Dispatchers.setMain(testDispatcher)
        attachBundledCatalog(mockContext)
        System.clearProperty(HELD_PROPERTY)
        assertRuleParksMatchParkMs()
    }

    /** The settle and release waits ride on [PARK_MS] matching the rule's
     *  waitFor bound; a drifted bound would close the window early (or hold
     *  the writer past every wait) and green or red the pin for the wrong
     *  reason, so the drift itself fails the test. The read goes through
     *  the ONE repo-file locator, on the SOURCE file the agent scripts from
     *  (the processed classpath copy can go stale), riding Dispatchers.IO
     *  (the @Before runs on the test Main thread). */
    private fun assertRuleParksMatchParkMs() {
        val rules = runBlocking {
            withContext(Dispatchers.IO) { RepoFiles.readText("src/test/resources/byteman/rules.btm") }
        }
        val bound = Regex("""waitFor\("byteman\.1298\.writer\.hold",\s*(\d+)\)""").find(rules)
            ?: throw AssertionError("no waitFor bound for byteman.1298.writer.hold in rules.btm")
        assertEquals("rules.btm park bound drifted from PARK_MS for the 1298 writer rule",
            PARK_MS, bound.groupValues[1].toLong())
    }

    @After
    fun disarmRule() {
        System.clearProperty(ARM_PROPERTY)
        System.clearProperty(HELD_PROPERTY)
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

    /** The hops this pin's failure must name, all SYNCHRONOUS reads: the
     *  window's observable sides (the park marker, the writer job, the flow
     *  emission mirror) plus the two shared-chain staples (records, the
     *  catalog state). The saved path renders relative to the test's
     *  filesDir sandbox; the content contract for public CI logs. */
    private fun chainState(): String = buildString {
        append("parked=").append(System.getProperty(HELD_PROPERTY) != null)
        append('\n')
        append("savedPathObserved=").append(observedSavedPath?.let { path ->
            File(path).relativeToOrNull(ds.context.filesDir)?.path ?: File(path).name
        } ?: "null")
        append('\n')
        append("provider.records=").append(recordsProvider.records.value.size).append(" records")
        append('\n')
        append("catalogStates=")
        viewModel.catalogStates.value.entries
            .joinTo(this, separator = ", ") { (id, s) -> "$id=${s.downloadedVariants}" }
    }

    private suspend fun TestScope.awaitChain(
        what: String,
        predicate: suspend () -> Boolean,
    ) = await(what, state = ::chainState, predicate = predicate)

    /** The pin only discriminates while the writer is parked: if the fresh
     *  join landed after the park self-released (a loaded host stretched
     *  it), the records mutation would fire outside the window and the pin
     *  would pass vacuously, so the inversion itself fails the test. The
     *  250ms slack covers the awaits' 20ms poll granularity. */
    private fun assertFreshJoinLandedInsideThePark(parkedAt: Long) {
        val freshAt = System.currentTimeMillis()
        assertTrue(
            "timing inversion: the fresh join took ${freshAt - parkedAt}ms, " +
                "past the ${PARK_MS}ms park, so this run discriminated nothing",
            freshAt - parkedAt < PARK_MS + 250)
    }

    @Test
    fun `a records sweep inside the writer commit window cannot pin pre-write presence`() = runTest {
        val legacy = legacyV3Dir()
        val v4 = v4StorageDir()
        // Seed the pre-write state through the REAL write path (DataStore
        // and cache agree on v3 before the window opens). A direct suspend
        // call: the DataStore edit runs on the store's own IO scope and
        // resumes this body, like every real-IO read in these suites.
        prefs.saveSherpaModelPath(BuiltInBackendIds.GIGAAM, legacy.absolutePath)
        viewModel = buildViewModel()
        awaitChain("both variants present before the switch") {
            gigaamVariants() == setOf("v3", "v4")
        }
        // The mirror rides the real flow (onStart cache seed, then the
        // DataStore emissions): v3 now, v4 the moment the pin's write
        // commits, even while the cache still serves v3.
        applicationScope.launch(Dispatchers.IO) {
            prefs.sherpaModelPath(BuiltInBackendIds.GIGAAM).collect { observedSavedPath = it }
        }

        // Open the production window. The pin's save is the only gigaam
        // path write while armed; the rule parks it after the DataStore
        // commit (the emission is out) and before the cache update.
        System.setProperty(ARM_PROPERTY, "true")
        val writer: Job = applicationScope.launch(Dispatchers.IO) {
            prefs.saveSherpaModelPath(BuiltInBackendIds.GIGAAM, v4.absolutePath)
        }
        awaitChain("the writer parked inside the commit-to-cache window") {
            System.getProperty(HELD_PROPERTY) != null
        }
        val parkedAt = System.currentTimeMillis()

        // The committed write fires the path collector's fresh sweep while
        // the cache still serves v3; its publication makes the fresh epoch
        // the watermark every later sweep must carry fresh input past.
        awaitChain("the fresh join reverted v3 after the switch") {
            gigaamVariants() == setOf("v4")
        }
        assertFreshJoinLandedInsideThePark(parkedAt)

        // The records mutation starts inside the STILL-OPEN window: the
        // sweep takes a younger start epoch than the fresh publication
        // (it starts after it) and its fallback read is cache-served
        // pre-write v3. The record links a PARAKEET variant on purpose:
        // its linked presence can only come from a sweep that started
        // AFTER this mutation (the fresh sweep snapshotted the records
        // before it), so awaiting it below proves the records sweep
        // actually ran and published, keeping the pin from going green
        // vacuously if that trigger ever stops firing sweeps.
        (recordsProvider.records as MutableStateFlow).value = listOf(linkedParakeetRecord())

        // The sweep-ran proof: parakeet's linked presence is observable
        // ONLY through the post-mutation records sweep (no disk copy, no
        // saved path, and the fresh sweep's records snapshot predates the
        // mutation).
        awaitChain("the records sweep published the linked presence") {
            viewModel.catalogStates.value[BuiltInBackendIds.PARAKEET]
                ?.downloadedVariants?.contains(linkedParakeetVariant.name) == true
        }

        // Wait out the park: the writer self-releases at PARK_MS, by which
        // point the records sweep (fired seconds earlier, milliseconds to
        // reach the entry) has published whatever it read.
        awaitChain("the writer released and completed") { writer.isCompleted }

        assertEquals("a records sweep inside the commit window must ride post-commit path values",
            setOf("v4"), gigaamVariants())
    }

    /** The catalog variant the fired record links to: its linked presence
     *  is the sweep-ran proof, and only a post-mutation records sweep can
     *  publish it (no disk copy, no saved path, and the fresh sweep's
     *  records snapshot predates the mutation). */
    private val linkedParakeetVariant by lazy {
        com.antivocale.app.data.catalog.BundledCatalog
            .byId(BuiltInBackendIds.PARAKEET)!!.variants.first()
    }

    /** A record linked to that PARAKEET variant: the records emission
     *  must trigger the sweep without touching any gigaam state under
     *  test. */
    private fun linkedParakeetRecord(): ExternalModelRecord = ExternalModelRecord(
        id = "rec-1298", displayName = "1298 window trigger",
        dir = File(ds.context.filesDir, "external/rec-1298").absolutePath,
        family = ModelFamily.WHISPER, modelType = "whisper",
        languages = listOf("tr"), source = ExternalModelSource.LOCAL, sourceUrl = null,
        files = emptyMap(), sizeBytes = 0L, importedAt = 0L,
        linkedCatalog = com.antivocale.app.data.LinkedCatalogRef(
            BuiltInBackendIds.PARAKEET, linkedParakeetVariant.dirName),
    )
}
