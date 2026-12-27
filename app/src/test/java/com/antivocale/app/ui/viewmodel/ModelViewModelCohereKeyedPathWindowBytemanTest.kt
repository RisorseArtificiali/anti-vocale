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
 * TASK-1310 CohereKeyedPathWindow: the deterministic proof of the keyed
 * commit-to-cache window the cohere card kept after TASK-1298 (the six
 * keyed entries) and TASK-1301 (the generic llm path). The REAL
 * [PreferencesManagerImpl.saveSherpaModelPath] commits the KEYED
 * preference in two steps: the DataStore edit and, one resumption later,
 * the in-memory cache update that [ModelViewModel.refreshCatalogEntry]'s
 * keyed fallback serves through the flow's onStart seed. The cohere entry
 * stayed outside the path collector's combine, so no fresh sweep ever
 * followed ANY keyed write for it (the orchestrator's corrupt-sibling
 * heal, deleteModel's keyed arm, ModelActivator's headless
 * activateCatalog, the debug SPI op): a records sweep starting inside
 * that window read the PRE-WRITE cached path and its publication was the
 * last word until the next trigger. The pin's writer is heal-shaped (a
 * keyed save of a validating sibling variant DIR, exactly what
 * TranscriptionOrchestrator's heal persists), and the visible failure is
 * the card regressing from the sibling dir back to the corrupt variant's
 * dir.
 *
 * The fixtures sit OUTSIDE the entry's storage root on purpose: the
 * saved-path join (savedPathInfo) validates a legacy-layout dir anywhere,
 * while the storage-dir scan cannot see it, so the card's modelPath and
 * downloadedVariants derive from the saved-path join ALONE and the pin
 * observes exactly that lane.
 *
 * The fake cannot show this window (its write is one atomic StateFlow
 * assignment), so the pin runs the real impl over [TempDataStoreRule]'s
 * temp DataStore, a harness mirroring ModelViewModelUseModelPersistenceTest's
 * (the pin family's deliberate near-copy convention), and
 * opens the production window with the rules.btm park at INVOKE of the
 * cache update inside saveSherpaModelPath, KEYED ON THE ENTRYID ARGUMENT
 * (a rule without that guard would park any test's unrelated keyed
 * write): the writer is held strictly after the commit and strictly
 * before the cache write. The pin then waits for the committed value on a
 * real collector of the keyed flow (the emission the fixed tree's
 * collector rides; the unfixed tree has no other observable fresh
 * publication), fires the records mutation inside the still-open window,
 * proves that sweep ran through the linked-presence publication, and
 * asserts that publication landed while the writer was STILL parked (the
 * guard whose absence on the 1298 pin is TASK-1304; a delayed sweep would
 * read the post-release cache and green this pin vacously). Red on the
 * unfixed tree: the records sweep re-pins the old dir. The park bound (8s)
 * outlasts the records sweep's ride to the entry by orders of magnitude;
 * the held marker set before the wait is the rule-health signal (the
 * TASK-387 pattern), and [BytemanSandboxRunner] because the hook classes
 * are Robolectric-sandboxed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(BytemanSandboxRunner::class)
@Config(application = Application::class)
class ModelViewModelCohereKeyedPathWindowBytemanTest : ViewModelTeardownTest() {

    private companion object {
        /** Mirrors the rule's waitFor bound in rules.btm (one number lives
         *  there); the writer-release wait and the drift guard below read it. */
        const val PARK_MS = 8_000L
        const val ARM_PROPERTY = "byteman.1310.writer"
        const val HELD_PROPERTY = "byteman.1310.writer.held"
    }

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private val recordsProvider = FakeExternalRecordsProvider()

    @get:Rule
    val ds = TempDataStoreRule("mvm-1310-cohere-window")

    private val prefs: PreferencesManagerImpl get() = ds.prefs
    private lateinit var viewModel: ModelViewModel

    /** The mocked Context wrapping the Robolectric app's filesDir. */
    private val mockContext: Context by lazy { mockStrContext(ds.context.filesDir) }

    /** The keyed flow's latest emission, mirrored on a real collector so
     *  the chain state below reads it synchronously (a suspend read here
     *  would ride the test scheduler's virtual clock; the TASK-1271
     *  state-render lesson). The commit inside the window is observable on
     *  this mirror while the cache still serves the old value. */
    @Volatile
    private var observedKeyedPath: String? = null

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
     *  reason, so the drift itself fails the test. The read goes through the
     *  ONE repo-file locator, on the SOURCE file the agent scripts from
     *  (the processed classpath copy can go stale), riding Dispatchers.IO
     *  (the @Before runs on the test Main thread). */
    private fun assertRuleParksMatchParkMs() {
        val rules = runBlocking {
            withContext(Dispatchers.IO) { RepoFiles.readText("src/test/resources/byteman/rules.btm") }
        }
        val bound = Regex("""waitFor\("byteman\.1310\.writer\.hold",\s*(\d+)\)""").find(rules)
            ?: throw AssertionError("no waitFor bound for byteman.1310.writer.hold in rules.btm")
        assertEquals("rules.btm park bound drifted from PARK_MS for the 1310 writer rule",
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

    private fun cohereModelPath(): String? =
        viewModel.catalogStates.value[BuiltInBackendIds.COHERE_TRANSCRIBE]?.modelPath

    private fun cohereDownloaded(): Set<String> =
        viewModel.catalogStates.value[BuiltInBackendIds.COHERE_TRANSCRIBE]?.downloadedVariants ?: emptySet()

    /** The hops this pin's failure must name, all SYNCHRONOUS reads: the
     *  window's observable sides (the park marker, the writer job, the flow
     *  emission mirror) plus the two shared-chain staples (records, the
     *  catalog state). The paths render relative to the test's filesDir
     *  sandbox; the content contract for public CI logs. */
    private fun chainState(): String = buildString {
        append("parked=").append(System.getProperty(HELD_PROPERTY) != null)
        append('\n')
        append("keyedObserved=").append(observedKeyedPath?.let { path ->
            File(path).relativeToOrNull(ds.context.filesDir)?.path ?: File(path).name
        } ?: "null")
        append('\n')
        append("provider.records=").append(recordsProvider.records.value.size).append(" records")
        append('\n')
        append("catalogStates=")
        viewModel.catalogStates.value.entries
            .joinTo(this, separator = ", ") { (id, s) ->
                "$id=${s.downloadedVariants}${s.modelPath?.let { " path=" + File(it).name } ?: ""}"
            }
    }

    private suspend fun TestScope.awaitChain(
        what: String,
        predicate: suspend () -> Boolean,
    ) = await(what, state = ::chainState, predicate = predicate)

    /** The commit-mirror await must land inside the park: a mirror update
     *  after the park self-released means this run never held the window
     *  open while the records sweep read, so the pin discriminated nothing
     *  and the inversion itself fails the test. The 250ms slack covers the
     *  awaits' 20ms poll granularity. */
    private fun assertCommitLandedInsideThePark(parkedAt: Long) {
        val freshAt = System.currentTimeMillis()
        assertTrue(
            "timing inversion: the committed write took ${freshAt - parkedAt}ms to reach the " +
                "mirror, past the ${PARK_MS}ms park, so this run discriminated nothing",
            freshAt - parkedAt < PARK_MS + 250)
    }

    /** A validating legacy-layout dir for one cohere variant, OUTSIDE the
     *  entry's storage root: savedPathInfo's join validates it, the
     *  storage-dir scan cannot see it, so the card's modelPath and
     *  downloadedVariants observe the saved-path lane alone. */
    private fun legacyCohereDir(variantName: String): File {
        val variant = cohereEntry.variants.first { it.name == variantName }
        val dir = File(ds.context.filesDir, "legacy-1310/${variant.dirName}")
        dir.mkdirs()
        File(dir, variant.files.first().name).writeText("1310 cohere window fixture bytes")
        return dir
    }

    private val cohereEntry by lazy {
        com.antivocale.app.data.catalog.BundledCatalog.byId(BuiltInBackendIds.COHERE_TRANSCRIBE)!!
    }

    @Test
    fun `a records sweep inside the keyed commit window cannot pin the pre-write path`() = runTest {
        val oldDir = legacyCohereDir("nano-en")
        val newDir = legacyCohereDir("nano-it")
        // Seed the pre-write state through the REAL write path (DataStore
        // and cache agree on the old dir before the window opens).
        prefs.saveSherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE, oldDir.absolutePath)
        viewModel = buildViewModel()
        awaitChain("the cohere card shows the seeded dir") {
            cohereModelPath() == oldDir.absolutePath && "nano-en" in cohereDownloaded()
        }
        // The mirror rides the real keyed flow (onStart cache seed, then
        // the DataStore emissions): the old dir now, the new one the moment
        // the pin's write commits, even while the cache still serves the
        // old value.
        applicationScope.launch(Dispatchers.IO) {
            prefs.sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).collect { observedKeyedPath = it }
        }

        // Open the production window. The pin's save is the only keyed
        // cohere write while armed; the rule parks it after the DataStore
        // commit (the emission is out) and before the cache update.
        System.setProperty(ARM_PROPERTY, "true")
        val writer: Job = applicationScope.launch(Dispatchers.IO) {
            prefs.saveSherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE, newDir.absolutePath)
        }
        awaitChain("the writer parked inside the commit-to-cache window") {
            System.getProperty(HELD_PROPERTY) != null
        }
        val parkedAt = System.currentTimeMillis()

        // The committed write is observable while the cache still serves the
        // old dir. This is the emission the fixed tree's path collector
        // rides through its cohere member; the unfixed tree has no fresh
        // publication to await, so the mirror is the one fresh-side signal
        // that exists on BOTH trees.
        // Determinism note: the await below observes the KEYED FLOW's
        // mirror, not the combine, so the records mutation may fire before
        // the collector has set lastCombinedSavedPaths; the pin stays green
        // in that interleaving only through the sweep epoch gate (a records
        // sweep that read the stale map necessarily allocated an older
        // epoch than the collector's fresh sweep, whose post-commit
        // publication then wins the in-CAS gate). Copy this await shape
        // only where that backstop exists.
        awaitChain("the committed write is out while the cache lags") {
            observedKeyedPath == newDir.absolutePath && !writer.isCompleted
        }
        assertCommitLandedInsideThePark(parkedAt)

        // The records mutation starts inside the STILL-OPEN window: the
        // sweep carries a start epoch no later publication of this write can
        // beat and its fallback read is cache-served pre-write. The record
        // links a PARAKEET variant on purpose: its linked presence can only
        // come from a sweep that started AFTER this mutation, so awaiting it
        // below proves the records sweep actually ran and published (the
        // sweep-ran proof; no disk copy and no saved path exist for it).
        (recordsProvider.records as MutableStateFlow).value = listOf(linkedParakeetRecord())

        // The sweep-ran proof: parakeet's linked presence is observable
        // ONLY through the post-mutation records sweep.
        awaitChain("the records sweep published the linked presence") {
            viewModel.catalogStates.value[BuiltInBackendIds.PARAKEET]
                ?.downloadedVariants?.contains(linkedParakeetVariant.name) == true
        }
        // Born-here TASK-1304 guard: the linked-presence publication must
        // have landed while the writer was STILL parked. A records sweep
        // delayed past the park's self-release reads the post-write cache
        // and would green this pin vacuously on the fixed and unfixed tree
        // alike, so the inversion itself fails the test.
        assertTrue(
            "park expired before the records sweep published: the sweep read the " +
                "post-release cache, so this run discriminated nothing",
            !writer.isCompleted)

        // Wait out the park: the writer self-releases at PARK_MS, by which
        // point the records sweep (fired seconds earlier, milliseconds to
        // reach the entry) has published whatever it read.
        awaitChain("the writer released and completed") { writer.isCompleted }

        // Names, not paths, in the asserts: the failure text stays inside
        // the public-logs content contract (the fixture dir names are
        // unique in this sandbox, so the name IS the value under test).
        // A heal-shaped write (the sibling-dir save): the card's modelPath
        // and the saved-join variant both ride the fresh value.
        assertEquals("a records sweep inside the commit window must ride post-commit path values",
            newDir.name, cohereModelPath()?.let { File(it).name })
        assertEquals("the saved-path join must mark the sibling variant present",
            true, "nano-it" in cohereDownloaded())
    }

    /** The catalog variant the fired record links to: its linked presence
     *  is the sweep-ran proof, and only a post-mutation records sweep can
     *  publish it (no disk copy, no saved path). */
    private val linkedParakeetVariant by lazy {
        com.antivocale.app.data.catalog.BundledCatalog
            .byId(BuiltInBackendIds.PARAKEET)!!.variants.first()
    }

    /** A record linked to that PARAKEET variant: the records emission
     *  must trigger the sweep without touching any cohere state under
     *  test. */
    private fun linkedParakeetRecord(): ExternalModelRecord = ExternalModelRecord(
        id = "rec-1310", displayName = "1310 cohere window trigger",
        dir = File(ds.context.filesDir, "external/rec-1310").absolutePath,
        family = ModelFamily.WHISPER, modelType = "whisper",
        languages = listOf("tr"), source = ExternalModelSource.LOCAL, sourceUrl = null,
        files = emptyMap(), sizeBytes = 0L, importedAt = 0L,
        linkedCatalog = com.antivocale.app.data.LinkedCatalogRef(
            BuiltInBackendIds.PARAKEET, linkedParakeetVariant.dirName),
    )
}
