package com.antivocale.app.ui.viewmodel

import android.app.Application
import android.content.Context
import com.antivocale.app.byteman.BytemanSandboxRunner
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.testing.RepoFiles
import com.antivocale.app.testing.attachBundledCatalog
import com.antivocale.app.testing.await
import com.antivocale.app.testing.awaitProgressDeliveryVerified
import com.antivocale.app.testing.mockStrContext
import java.io.File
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
import org.robolectric.annotation.Config

/**
 * TASK-1301 reopen: the deterministic proof of the
 * ModelViewModelDownloadCompletionPathTest bistability that redded twice in
 * four full runs on 2026-12-26. Mechanism (every hop verified on code, the
 * runtime proof is this pin): the completion handler publishes the
 * completed variant through the UNGATED updateEntry on the test dispatcher,
 * then its llm/cohere arm's saveModelPath write (a viewModelScope(IO)
 * launch) fires the path collector's combine, and the sweep that emission
 * triggers re-derives the card from DISK: the catalog probe looks under
 * filesDir/<storageDir ?: id>/<dirName> (CatalogModelDownloader's
 * modelStorageDir; filesDir/models for the llm entry), while the test
 * fixture's completedVariantDir put the directory under filesDir/<dirName>
 * itself, so the sweep's publication DROPS the variant and the completion
 * await passes only when its poll wins the race against that publication.
 *
 * The rules.btm rendezvous forces the losing interleaving every run: the
 * handler thread parks at handleCatalogProgress's EXIT (strictly after the
 * ungated publication, strictly before the test thread can re-read the
 * state) and only a sweep BORN FROM THE WRITE releases it, proven by the
 * marker chain sweepborn (refreshAllCatalogEntries entered with an input
 * map that already carries the written bundle's PATH, so the sweep read
 * post-commit values: only the combine emission this write fired matches,
 * since init and records sweeps pass the empty default map and the
 * combine's own first emission carries the pre-write path, which lives at
 * a different location under the test's temp filesDir) -> published (the
 * sweep overload updateEntry(String,long,Function1) RETURNED for the entry
 * under test, so the sweep's publication is already committed); the saved
 * marker (saveModelPath returned) is a diagnostic that rides the same
 * chain. A green therefore cannot come from an expired park: the test
 * asserts the held and published markers directly, and the red on the
 * unfixed tree lands on the shared completion-state await, the exact
 * failure shape the nightly runs showed.
 *
 * The FIX this pin guards is the fixture's placement
 * (completedVariantDir): once the directory sits where the catalog looks,
 * the same forced interleaving must PRESERVE the variant, which is the
 * production-shaped claim (a sweep after a completion keeps the card's
 * downloaded state). Construction, emission and the completion await are
 * the SAME top-level helpers ModelViewModelDownloadCompletionPathTest uses,
 * so the pin cannot drift from the tests it guards, and
 * [BytemanSandboxRunner] because the hooked classes are
 * Robolectric-sandboxed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(BytemanSandboxRunner::class)
@Config(application = Application::class)
class ModelViewModelCompletionSweepOrderBytemanTest : ViewModelTeardownTest() {

    private companion object {
        /** Mirrors the rule's waitFor bound in rules.btm (one number lives
         *  there); the drift assert below reads it back. */
        const val PARK_MS = 8_000L
        const val ARM_PROPERTY = "byteman.1301b.order"
        const val HELD_PROPERTY = "byteman.1301b.order.held"
        const val SAVED_PROPERTY = "byteman.1301b.saved"
        const val SWEEPBORN_PROPERTY = "byteman.1301b.sweepborn"
        const val PUBLISHED_PROPERTY = "byteman.1301b.published"
        const val ENTRY_PROPERTY = "byteman.1301b.entry"
        const val FRESH_PROPERTY = "byteman.1301b.fresh"

        /** Every marker the rules and the test share. ONE list drives both
         *  the setup clear and the teardown clear: a marker added to only
         *  one of two hand-kept lists is exactly the stale-marker
         *  wrong-reason-green vector (a published left over from a prior
         *  red would satisfy the next test's rendezvous await instantly). */
        val MARKER_PROPERTIES = listOf(
            HELD_PROPERTY, SAVED_PROPERTY, SWEEPBORN_PROPERTY,
            PUBLISHED_PROPERTY, ENTRY_PROPERTY, FRESH_PROPERTY, ARM_PROPERTY,
        )
    }

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private val recordsProvider = FakeExternalRecordsProvider()
    private lateinit var fakePrefs: FakePreferencesManager
    private lateinit var viewModel: ModelViewModel

    /** Real temp dir backing the mocked Context's filesDir. */
    private val filesRoot = Files.createTempDirectory("mvm-1301b-order").toFile()

    private val mockContext: Context = mockStrContext(filesRoot)

    /** The seeded ACTIVE model (another variant of the family): a plain file. */
    private val activeFile = File(filesRoot, "active-model.litertlm")

    @Before
    fun setup() {
        assumeTrue(System.getProperty("byteman.agent") == "true")
        Dispatchers.setMain(testDispatcher)
        attachBundledCatalog(mockContext)
        activeFile.writeText("active-bundle-fixture")
        MARKER_PROPERTIES.forEach(System::clearProperty)
        assertRuleParkMatchesParkMs()
    }

    /** The park bound must stay [PARK_MS]: a drifted bound would hold the
     *  handler past every wait (or release it before the sweep can publish)
     *  and red or green the pin for the wrong reason, so the drift itself
     *  fails the test. The read goes through the ONE repo-file locator, on
     *  the SOURCE file the agent scripts from (the processed classpath copy
     *  can go stale), riding Dispatchers.IO (the @Before runs on the test
     *  Main thread). */
    private fun assertRuleParkMatchesParkMs() {
        val rules = runBlocking {
            withContext(Dispatchers.IO) { RepoFiles.readText("src/test/resources/byteman/rules.btm") }
        }
        val bound = Regex("""waitFor\("${ARM_PROPERTY}\.wait",\s*(\d+)\)""").find(rules)
            ?: throw AssertionError("no waitFor bound for ${ARM_PROPERTY}.wait in rules.btm")
        assertEquals("rules.btm park bound drifted from PARK_MS for the 1301b order rule",
            PARK_MS, bound.groupValues[1].toLong())
    }

    @After
    fun disarmRules() {
        MARKER_PROPERTIES.forEach(System::clearProperty)
    }

    override fun afterTeardown() {
        filesRoot.deleteRecursively()
    }

    private fun buildViewModel(): ModelViewModel {
        fakePrefs = FakePreferencesManager()
        // The "another llm model is active" seed: a showing model name, so
        // the completion arm's own write is observable (auto-select closed).
        fakePrefs._modelPath.value = activeFile.absolutePath
        fakePrefs._transcriptionBackend.value = com.antivocale.app.transcription.LlmTranscriptionBackend.BACKEND_ID
        return register(downloadCompletionPathViewModel(
            preferencesManager = fakePrefs,
            ctx = mockContext,
            recordsProvider = recordsProvider,
            applicationScope = applicationScope,
        ))
    }

    /** The hops a failure must name: the marker chain (the forced
     *  interleaving's own state) plus the catalog cards. Names, not paths:
     *  the public-logs content contract. */
    private fun chainState(): String = buildString {
        append("held=").append(System.getProperty(HELD_PROPERTY) != null)
        append(" saved=").append(System.getProperty(SAVED_PROPERTY) != null)
        append(" sweepborn=").append(System.getProperty(SWEEPBORN_PROPERTY) != null)
        append(" published=").append(System.getProperty(PUBLISHED_PROPERTY) != null)
        append('\n')
        append("catalogStates=")
        viewModel.catalogStates.value.entries
            .joinTo(this, separator = ", ") { (id, s) ->
                "$id=${s.downloadedVariants}${s.modelPath?.let { " path=" + File(it).name } ?: ""}"
            }
    }

    /** The shared body of both arms: arm the rules, force the interleaving,
     *  prove the rendezvous, then require the completion state to survive
     *  the sweep that already ran. */
    private suspend fun TestScope.completionSurvivesItsOwnSweep(
        entryId: String,
        variantName: String,
    ) {
        val dir = completedVariantDir(filesRoot, entryId, variantName)
        val bundle = com.antivocale.app.transcription.LlmTranscriptionBackend.litertlmBundleIn(dir)!!
        // TASK-1164 slice 2: the cohere arm's write is the KEYED variant
        // directory (the lane its sweep reads); the gemma arm keeps the
        // generic bundle FILE. The discriminator and the final write
        // assert ride the lane each entry actually wrote.
        val cohere = com.antivocale.app.transcription.BuiltInBackendIds.isCohereTranscribe(entryId)
        val writtenPath = if (cohere) dir.absolutePath else bundle.absolutePath
        viewModel = buildViewModel()
        await("the active model name to show") {
            viewModel.uiState.value.modelName.isNotBlank()
        }
        // TASK-1371: prove the progressState collector before the single
        // completion emission this pin rides. The park rule binds to
        // DownloadState.Complete (rules.btm), so the benign Downloading
        // probe cannot trip it, and the proof runs with the rules still
        // disarmed.
        awaitProgressDeliveryVerified(viewModel, entryId, variantName)
        System.setProperty(ENTRY_PROPERTY, entryId)
        // The born-from-the-write discriminator: the sweep whose fresh-input
        // map already carries the WRITTEN VALUE's path read post-commit
        // values, so it can only be the combine emission the completion's
        // own write fired (the pre-write map carries the seeded active
        // file's path on the llm member and null on the cohere one, both
        // different locations under the test's temp filesDir, so the match
        // is structural, not filename luck).
        System.setProperty(FRESH_PROPERTY, writtenPath)
        System.setProperty(ARM_PROPERTY, "true")
        emitCompletion(entryId, variantName, dir)

        // The rendezvous await: the sweep BORN FROM THE WRITE published the
        // entry and released the parked handler. The held-marker assert
        // below is the no-timeout-pass guard: an expired waitFor would
        // return with published still null and red HERE, on rule health,
        // never green.
        await("the post-write sweep to publish the held entry", state = ::chainState) {
            System.getProperty(PUBLISHED_PROPERTY) != null
        }
        assertTrue(
            "the completion handler never parked: the hold rule did not fire, " +
                "so this run forced nothing",
            System.getProperty(HELD_PROPERTY) != null)
        // The saved marker is deliberately NOT asserted: it lands at
        // saveModelPath's EXIT, which the combine sweep can overtake (the
        // rules.btm note on that marker), so asserting it here would flake
        // on a loaded runner. TASK-1164 slice 2: the cohere arm's write is
        // saveSherpaModelPath, so that diagnostic rule never fires for it
        // at all; the born-from-the-write proof is sweepborn's
        // fresh-path check, which is strictly stronger (the sweep's INPUT
        // already carried the written value); saved only renders in
        // chainState for red diagnostics.

        // THE red on the unfixed tree lands here: the sweep's publication,
        // already committed before the park released, dropped the variant.
        awaitCompletionProcessed(viewModel, entryId, variantName, state = ::chainState)

        // AC#5's production-shaped claim: with the park released only AFTER
        // the sweep's publication, the state below is POST-SWEEP state, and
        // a completion's variant must still be in it.
        val postSweep = viewModel.catalogStates.value[entryId]!!
        assertTrue(
            "the sweep born from the completion write dropped the completed " +
                "variant from the card: $entryId=${postSweep.downloadedVariants}",
            postSweep.downloadedVariants.contains(variantName))
        // The completion's preference write precedes the sweep by the marker
        // chain, so it is final here.
        if (cohere) {
            assertEquals("the completion's keyed write must survive its own sweep",
                dir.absolutePath,
                fakePrefs._sherpaModelPath(
                    com.antivocale.app.transcription.BuiltInBackendIds.COHERE_TRANSCRIBE).value)
            assertEquals("the gemma lane keeps the seeded selection (one identity)",
                activeFile.absolutePath, fakePrefs._modelPath.value)
        } else {
            assertEquals("the completion's bundle write must survive its own sweep",
                bundle.absolutePath, fakePrefs._modelPath.value)
        }
    }

    @Test
    fun `a cohere completion's variant survives the sweep its own write triggers`() = runTest {
        completionSurvivesItsOwnSweep(com.antivocale.app.transcription.BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-de")
    }

    @Test
    fun `a gemma completion's variant survives the sweep its own write triggers`() = runTest {
        completionSurvivesItsOwnSweep(com.antivocale.app.transcription.LlmTranscriptionBackend.BACKEND_ID, "gemma-4-e2b")
    }
}
