package com.antivocale.app.ui.viewmodel

import android.content.Context
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.testing.attachBundledCatalog
import com.antivocale.app.testing.await
import com.antivocale.app.testing.mockStrContext
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.ModelActivator
import com.antivocale.app.transcription.SherpaModelManager
import com.antivocale.app.transcription.SilentModelDemoter
import com.antivocale.app.transcription.staticRegistry
import io.mockk.coVerify
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * TASK-1319: the delete fallback's cross-language guard for the Cohere
 * entry, and the unchanged fallback pin for every other multi-variant
 * entry. [ModelViewModel.deleteModel] re-resolves the active path after a
 * delete of the SAVED variant and re-saves whatever
 * [SherpaModelManager.resolveActiveModelPath] answered; that resolution
 * is catalog order with no language check, and every Cohere variant is a
 * distinct single-language bundle, so deleting the saved Italian variant
 * with German also installed silently wrote the German directory into
 * the keyed lane (the next request would decode Italian audio with the
 * German model). The fix routes the cohere fallback through the SAME
 * shared-language rule the orchestrator's corrupt-bundle heal rides
 * (TASK-1177), and an incompatible sibling now takes the arm's no-model
 * branch exactly as a null resolution does.
 *
 * The first test is RED FIRST on the unfixed tree: the keyed-lane await
 * fails with the foreign sibling's directory rendered in the chain
 * state. The second test pins that a NON-cohere multi-variant entry
 * (Whisper) keeps today's catalog-order fallback with no no-model side
 * effects. Construction follows ModelViewModelSavedPathPresenceTest
 * (FakePreferencesManager, mockStrContext over a real temp filesDir, the
 * real catalog through attachBundledCatalog, real storage-dir fixtures),
 * so resolveActiveModelPath and the validation gate run production code.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModelViewModelDeleteSiblingFallbackTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))
    private val recordsProvider = FakeExternalRecordsProvider()

    private lateinit var fakePrefs: FakePreferencesManager
    private lateinit var viewModel: ModelViewModel
    private lateinit var shareTargetManager: com.antivocale.app.data.ShareTargetManager
    private lateinit var shareShortcutManager: com.antivocale.app.data.ShareShortcutManager

    /** Real temp dir backing the mocked Context's filesDir. */
    private val filesRoot = Files.createTempDirectory("mvm-1319-sibling").toFile()

    private val mockContext: Context = mockStrContext(filesRoot)

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        attachBundledCatalog(mockContext)
    }

    override fun afterTeardown() {
        filesRoot.deleteRecursively()
    }

    private fun buildViewModel(savedEntryId: String, savedPath: String?): ModelViewModel {
        fakePrefs = FakePreferencesManager()
        savedPath?.let { fakePrefs._sherpaModelPath(savedEntryId).value = it }
        val store = ExternalModelStore(fakePrefs)
        val sharedDemoter = SilentModelDemoter(fakePrefs)
        shareTargetManager = mockk(relaxed = true)
        shareShortcutManager = mockk(relaxed = true)
        return register(ModelViewModel(
            preferencesManager = fakePrefs,
            activeModelRepository = ActiveModelRepository(fakePrefs, mockContext, staticRegistry(), recordsProvider),
            tokenManager = mockk(relaxed = true),
            backendManager = mockk(relaxed = true),
            llmManager = mockk(relaxed = true),
            shareTargetManager = shareTargetManager,
            shareShortcutManager = shareShortcutManager,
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

    /** A validating variant dir (complete real-catalog file set, non-empty
     *  bodies: ONNX completeness rejects zero-length files) under [parent]. */
    private fun variantDir(entryId: String, parent: File, variantName: String): File {
        val variant = com.antivocale.app.data.catalog.BundledCatalog
            .byId(entryId)!!.variant(variantName)!!
        val dir = File(parent, variant.dirName)
        dir.mkdirs()
        variant.files.forEach { File(dir, it.name).writeText("fixture-bytes") }
        return dir
    }

    private fun cohereStorageRoot(): File =
        SherpaModelManager.of(BuiltInBackendIds.COHERE_TRANSCRIBE).getModelStorageDir(mockContext)

    private fun keyedCohere(): String? = fakePrefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value

    private fun keyedWhisper(): String? = fakePrefs._sherpaModelPath(BuiltInBackendIds.WHISPER).value

    /** The observable state of the hops the cohere awaits poll (the keyed
     *  lane, the card the sweep re-derives, the refinement pin), rendered
     *  sandbox-relative for the failure message ONLY (the helper never
     *  evaluates this on the green path; no absolute path reaches a public
     *  CI log, the SavedPathPresence content contract). */
    private fun cohereChainState(): String = buildString {
        append("keyedCohere=").append(sandboxRelative(keyedCohere()))
        append('\n')
        val card = viewModel.catalogStates.value[BuiltInBackendIds.COHERE_TRANSCRIBE]
        append("cohereCard=").append(card?.downloadedVariants)
            .append(" path=").append(sandboxRelative(card?.modelPath))
        append('\n')
        append("refinement=").append(fakePrefs._refinementModelBackendId.value)
    }

    /** Sandbox-relative rendering for the failure message: null stays
     *  null, a path inside [filesRoot] loses the sandbox prefix, anything
     *  outside keeps only its file name. */
    private fun sandboxRelative(path: String?): String {
        if (path == null) return "null"
        val file = File(path)
        return file.relativeToOrNull(filesRoot)?.path ?: file.name
    }

    /** The class's one await shape for the cohere lane (the AC7 convention:
     *  binding the renderer HERE means a future await cannot silently ship
     *  without the hop state). */
    private suspend fun TestScope.awaitCohere(
        what: String,
        predicate: suspend () -> Boolean,
    ) = await(what, state = ::cohereChainState, predicate = predicate)

    // ---- (a) the guard, RED FIRST on the unfixed tree (AC#1, AC#2) ----

    @Test
    fun `deleting the saved cohere variant with a foreign-language sibling clears the lane, no silent switch`() = runTest {
        val root = cohereStorageRoot()
        val itDir = variantDir(BuiltInBackendIds.COHERE_TRANSCRIBE, root, "nano-it")
        val deDir = variantDir(BuiltInBackendIds.COHERE_TRANSCRIBE, root, "nano-de")
        viewModel = buildViewModel(BuiltInBackendIds.COHERE_TRANSCRIBE, itDir.absolutePath)
        // The refinement pin rides the entry: the no-model arm must retire
        // it (a pin on a lane with no loadable model would silently skip
        // every fast pass, TASK-761).
        fakePrefs._refinementModelBackendId.value = BuiltInBackendIds.COHERE_TRANSCRIBE
        awaitCohere("both cohere variants present before the delete") {
            viewModel.catalogStates.value[BuiltInBackendIds.COHERE_TRANSCRIBE]
                ?.downloadedVariants == setOf("nano-it", "nano-de")
        }

        viewModel.deleteModel(BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-it")

        awaitCohere("the deleted variant's storage dir reclaimed") { !itDir.exists() }
        // THE RED: on the unfixed tree the keyed lane holds the German
        // sibling's directory here (catalog order, no language check).
        awaitCohere("the keyed lane cleared, no foreign-language fallback") { keyedCohere() == null }
        // AC#2: the no-model arm, exactly the activePath == null contract.
        awaitCohere("the ui state emptied") {
            viewModel.uiState.value.modelPath == "" && viewModel.uiState.value.modelName == ""
        }
        awaitCohere("the refinement pin reset") {
            fakePrefs._refinementModelBackendId.value == ""
        }
        coVerify(exactly = 1) {
            shareTargetManager.onModelDeletedNow(BuiltInBackendIds.COHERE_TRANSCRIBE)
        }
        coVerify(exactly = 1) { shareShortcutManager.refresh() }
        assertNull(keyedCohere())
        // The sibling stays installed (the honest card: present, unselected).
        assertTrue("the foreign sibling must stay installed", deDir.exists())
    }

    /** TASK-1358 AC3: the Models-tab delete (the no-sibling clear arm) drops the entry's drift flag. */
    @Test
    fun `deleting the saved variant drops the entry's drift flag`() = runTest {
        val root = cohereStorageRoot()
        val itDir = variantDir(BuiltInBackendIds.COHERE_TRANSCRIBE, root, "nano-it")
        variantDir(BuiltInBackendIds.COHERE_TRANSCRIBE, root, "nano-de")
        viewModel = buildViewModel(BuiltInBackendIds.COHERE_TRANSCRIBE, itDir.absolutePath)
        fakePrefs._healedPathDrift.value = setOf(BuiltInBackendIds.COHERE_TRANSCRIBE)
        awaitCohere("both cohere variants present before the delete") {
            viewModel.catalogStates.value[BuiltInBackendIds.COHERE_TRANSCRIBE]
                ?.downloadedVariants == setOf("nano-it", "nano-de")
        }

        viewModel.deleteModel(BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-it")

        awaitCohere("the drift flag dropped with the lane") {
            fakePrefs.healedPathDrift.first().isEmpty()
        }
    }

    // ---- (b) the guard judges a TAKEOVER only (simplify round, TASK-1319) ----

    @Test
    fun `deleting a non-saved cohere variant leaves the saved lane and the card slot untouched`() = runTest {
        val root = cohereStorageRoot()
        val itDir = variantDir(BuiltInBackendIds.COHERE_TRANSCRIBE, root, "nano-it")
        variantDir(BuiltInBackendIds.COHERE_TRANSCRIBE, root, "nano-de")
        viewModel = buildViewModel(BuiltInBackendIds.COHERE_TRANSCRIBE, itDir.absolutePath)
        awaitCohere("both cohere variants present before the delete") {
            viewModel.catalogStates.value[BuiltInBackendIds.COHERE_TRANSCRIBE]
                ?.downloadedVariants == setOf("nano-it", "nano-de")
        }

        // The deleted variant was NOT the saved one: no takeover happens, so
        // the language rule has nothing to judge. The keyed lane keeps the
        // saved Italian dir and the card's path slot keeps its plain
        // re-resolution, which in this two-variant fixture IS the saved
        // variant (with three or more installed variants the slot shows the
        // catalog-order pick, a pre-existing display arm this task does not
        // touch). A guard applied here would null the slot while the lane
        // still holds a valid pick, and no sweep re-derives it: no preference
        // write fires on this arm.
        viewModel.deleteModel(BuiltInBackendIds.COHERE_TRANSCRIBE, "nano-de")

        awaitCohere("the keyed lane still holds the saved variant") {
            keyedCohere() == itDir.absolutePath
        }
        awaitCohere("the card slot still describes the saved variant") {
            viewModel.catalogStates.value[BuiltInBackendIds.COHERE_TRANSCRIBE]
                ?.modelPath == itDir.absolutePath
        }
        coVerify(exactly = 0) {
            shareTargetManager.onModelDeletedNow(BuiltInBackendIds.COHERE_TRANSCRIBE)
        }
    }

    // ---- (c) the non-cohere pin: today's fallback unchanged (AC#3) ----

    @Test
    fun `a non-cohere multi-variant entry still falls back to its sibling in catalog order`() = runTest {
        val root = SherpaModelManager.of(BuiltInBackendIds.WHISPER).getModelStorageDir(mockContext)
        val smallDir = variantDir(BuiltInBackendIds.WHISPER, root, "small")
        val turboDir = variantDir(BuiltInBackendIds.WHISPER, root, "turbo")
        viewModel = buildViewModel(BuiltInBackendIds.WHISPER, smallDir.absolutePath)
        fakePrefs._refinementModelBackendId.value = BuiltInBackendIds.WHISPER
        // TASK-1358 (review F3): a heal debt armed before the delete must
        // not outlive the user's own model change.
        fakePrefs._healedPathDrift.value = setOf(BuiltInBackendIds.WHISPER)
        await("both whisper variants present before the delete") {
            viewModel.catalogStates.value[BuiltInBackendIds.WHISPER]
                ?.downloadedVariants == setOf("turbo", "small")
        }

        viewModel.deleteModel(BuiltInBackendIds.WHISPER, "small")

        await("the keyed lane falls back to the catalog-order sibling") {
            keyedWhisper() == turboDir.absolutePath
        }
        await("the drift flag cleared with the fallback takeover") {
            fakePrefs.healedPathDrift.first().isEmpty()
        }
        // The no-model arm must NOT fire: the pin survives and the share
        // retirement stays absent (today's behavior for every non-cohere
        // entry).
        assertEquals("the refinement pin must survive a sibling fallback",
            BuiltInBackendIds.WHISPER, fakePrefs._refinementModelBackendId.value)
        coVerify(exactly = 0) {
            shareTargetManager.onModelDeletedNow(BuiltInBackendIds.WHISPER)
        }
        assertTrue("the sibling must stay installed", turboDir.exists())
    }
}
