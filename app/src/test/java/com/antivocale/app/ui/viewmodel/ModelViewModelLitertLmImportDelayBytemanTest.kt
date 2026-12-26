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
import com.antivocale.app.data.LitertLmUrlImporter
import com.antivocale.app.transcription.ModelActivator
import com.antivocale.app.transcription.SilentModelDemoter
import com.antivocale.app.transcription.staticRegistry
import io.mockk.mockk
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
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
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TASK-1271 AC8: the deterministic delay arm of the LiteRT-LM list flake.
 * The 2026-12-25 firings of ModelViewModelLitertLmImportTest 'list failure
 * leaves preferences untouched and clears importing state' left the busy
 * flag stuck true past the private 5s poll loop, and the chain between the
 * flag's set (ModelViewModel.listLitertLmModels) and its clear (the same
 * coroutine's failure arm) holds NO loss shape: the only writers of the
 * flag are that coroutine's sequential true-then-false updates on a
 * conflated StateFlow whose [kotlinx.coroutines.flow.MutableStateFlow.update]
 * is an atomic CAS, and nothing cancels the scope before the asserts. So
 * the red can only be the IO worker stalled mid-chain past the budget.
 *
 * The rule in rules.btm parks the REAL importer's listModels at ENTRY, the
 * exact hop between the two updates, for [PARK_MS]: that parked shape was
 * RED on the retired private 5s loop (the loop observed the clear at
 * 3039ms with a 3s park, and never with a 6s park: the dose-response
 * boundary is the retired budget itself, red-first XMLs in
 * /tmp/av-1271i-runs) and is absorbed by the shared await's standard 30s
 * the migrated test now rides. The held marker is the rule-health signal,
 * so this pin can never green vacuously with the rule unfired.
 *
 * [BytemanSandboxRunner] because the rule target is a Robolectric-sandboxed
 * class; the rule is property-gated and one-shot, inert outside this test.
 * The parked URL fails the real repo-id parse when the park releases, so
 * the failure arm runs exactly as in the production flake, with no mock on
 * the parked hop.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(BytemanSandboxRunner::class)
class ModelViewModelLitertLmImportDelayBytemanTest : ViewModelTeardownTest() {

    private companion object {
        /** The retired private poll budget the 2026-12-25 reds burned. */
        const val RETIRED_LOOP_BUDGET_MS = 5_000L

        /** Mirrors the rule's waitFor bound in rules.btm (one number lives
         *  there); it must stay above the retired budget the pin proved
         *  against and well inside the shared await's 30s. */
        const val PARK_MS = 6_000L

        const val ARM_PROPERTY = "byteman.1271.lmlist"
        const val HELD_PROPERTY = "byteman.1271.lmlist.held"
    }

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private val recordsProvider = FakeExternalRecordsProvider()
    private lateinit var fakePrefs: FakePreferencesManager
    private lateinit var viewModel: ModelViewModel

    /** Real temp dir backing the mocked Context's filesDir. */
    private val filesRoot = Files.createTempDirectory("mvm-lmlist").toFile()

    private val mockContext: Context = mockStrContext(filesRoot)

    @Before
    fun setup() {
        assumeTrue(System.getProperty("byteman.agent") == "true")
        Dispatchers.setMain(testDispatcher)
        attachBundledCatalog(mockContext)
        System.clearProperty(HELD_PROPERTY)
        assertRuleParkMatchesParkMs()
        fakePrefs = FakePreferencesManager()
        val store = ExternalModelStore(fakePrefs)
        val sharedDemoter = SilentModelDemoter(fakePrefs)
        viewModel = register(ModelViewModel(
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
            // The REAL importer: the rule parks its listModels entry, and
            // the parked URL then fails the real repo-id parse on resume,
            // exercising the production failure arm with no mock on the hop.
            litertLmUrlImporter = LitertLmUrlImporter(mockk(relaxed = true)),
            externalCatalogRepository = mockk(relaxed = true),
            silentModelDemoter = sharedDemoter,
            modelActivator = ModelActivator(fakePrefs, sharedDemoter, store, staticRegistry()),
            applicationScope = applicationScope,
        ))
    }

    /** The park must stay above the retired budget for the red-first
     *  evidence to remain the budget boundary and well inside the shared
     *  await's 30s for the absorption; a drifted bound fails the test
     *  instead of waiting to matter, and the budget comparison means the
     *  rule and PARK_MS cannot be tuned below the boundary TOGETHER and
     *  keep the pin green. The read goes through the ONE repo-file
     *  locator, on the SOURCE file the agent scripts from, and rides
     *  Dispatchers.IO (the @Before runs on the test Main thread). */
    private fun assertRuleParkMatchesParkMs() {
        assertTrue("PARK_MS must exceed the retired budget the pin proves against",
            PARK_MS > RETIRED_LOOP_BUDGET_MS)
        val rules = runBlocking {
            withContext(Dispatchers.IO) {
                com.antivocale.app.testing.RepoFiles.readText("src/test/resources/byteman/rules.btm")
            }
        }
        val bound = Regex("""waitFor\("byteman.1271.lmlist.hold",\s*(\d+)\)""").find(rules)
            ?: throw AssertionError("no waitFor bound for byteman.1271.lmlist.hold in rules.btm")
        assertEquals("rules.btm park bound drifted from PARK_MS",
            PARK_MS, bound.groupValues[1].toLong())
    }

    @After
    fun disarmRule() {
        System.clearProperty(ARM_PROPERTY)
        System.clearProperty(HELD_PROPERTY)
    }

    override fun afterTeardown() {
        filesRoot.deleteRecursively()
    }

    /** The hops this pin's failure must name: the busy flag the predicate
     *  reads and the preferences the production test asserts stay untouched
     *  (ids, booleans and file names only, the AC7 content contract). */
    private fun chainState(): String =
        "litertLmImporting=${viewModel.uiState.value.litertLmImporting}" +
            ", backend=${fakePrefs._transcriptionBackend.value}" +
            ", llmPath=${fakePrefs._modelPath.value?.let { java.io.File(it).name } ?: "null"}" +
            ", candidates=${viewModel.uiState.value.litertLmCandidates.size}"

    private suspend fun TestScope.awaitChain(
        what: String,
        predicate: suspend () -> Boolean,
    ) = await(what, state = ::chainState, predicate = predicate)

    @Test
    fun `a mid-chain stall past the retired budget is absorbed by the shared await`() = runTest {
        System.setProperty(ARM_PROPERTY, "true")
        viewModel.listLitertLmModels("https://example.com/nope")
        // The set hop runs before the parked call, so it greens while the
        // IO worker is already parked inside listModels.
        awaitChain("the list call raises the importing flag") {
            viewModel.uiState.value.litertLmImporting
        }
        // Rule health: the park is engaged on the real importer method, so
        // the clear below is genuinely held off, not merely slow to start.
        awaitChain("the list call parked at the importer entry") {
            System.getProperty(HELD_PROPERTY) != null
        }
        // The absorbed stall: the 6s park held the clear past the retired
        // private 5s budget (the red-first shape) and the shared await's
        // standard budget rides it out.
        awaitChain("the list failure clears the importing flag") {
            !viewModel.uiState.value.litertLmImporting
        }
    }
}
