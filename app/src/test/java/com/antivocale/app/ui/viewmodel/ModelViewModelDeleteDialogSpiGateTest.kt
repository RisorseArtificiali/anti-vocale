package com.antivocale.app.ui.viewmodel

import android.app.Application
import android.content.Context
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.ExternalModelImporter
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakeExternalRecordsProvider
import com.antivocale.app.data.PreferencesManagerImpl
import com.antivocale.app.testing.DialogSpiBridge
import com.antivocale.app.testing.TempDataStoreRule
import com.antivocale.app.testing.attachBundledCatalog
import com.antivocale.app.testing.mockStrContext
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
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1315 review F2, the wiring half: the delete-confirm open handle
 * must validate the VARIANT too, not just the entry. The ModelTab call
 * site passes only variants of the entry's offered list, so a name the
 * entry does not declare (or an unknown entry) answers false and the op
 * turns that into the error envelope; a declared pair opens exactly like
 * the card's own delete control. Construction follows
 * ModelViewModelDemotionTest (real temp DataStore, real bundled catalog).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ModelViewModelDeleteDialogSpiGateTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()

    // A field (not inline in setup) so the harness cancels it.
    private val applicationScope = register(CoroutineScope(SupervisorJob()))

    @get:Rule
    val ds = TempDataStoreRule("prefs-del-dialog-gate")
    private val context: Context get() = ds.context
    private val prefs: PreferencesManagerImpl get() = ds.prefs
    private lateinit var viewModel: ModelViewModel

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(testDispatcher)
        val mockContext = mockStrContext(Files.createTempDirectory("del-dialog").toFile())
        attachBundledCatalog(mockContext)
        viewModel = register(ModelViewModel(
            preferencesManager = prefs,
            activeModelRepository = ActiveModelRepository(prefs, mockContext, staticRegistry(), FakeExternalRecordsProvider()),
            tokenManager = mockk(relaxed = true),
            backendManager = mockk(relaxed = true),
            llmManager = mockk(relaxed = true),
            shareTargetManager = mockk(relaxed = true),
            shareShortcutManager = mockk(relaxed = true),
            ctx = mockContext,
            backendRegistry = staticRegistry(),
            externalModelStore = ExternalModelStore(prefs),
            recordsProvider = FakeExternalRecordsProvider(),
            externalModelImporter = ExternalModelImporter(
                store = ExternalModelStore(prefs),
                filesRoot = { Files.createTempDirectory("del-dialog-ext").toFile() },
            ),
            litertLmUrlImporter = mockk(relaxed = true),
            externalCatalogRepository = mockk(relaxed = true),
            applicationScope = applicationScope,
            silentModelDemoter = SilentModelDemoter(prefs),
            modelActivator = ModelActivator(
                prefs,
                SilentModelDemoter(prefs),
                externalModelStore = ExternalModelStore(prefs),
                backendRegistry = staticRegistry(),
            ),
        ))
    }

    @After
    fun tearDown() {
        DialogSpiBridge.resetForTest()
    }

    @Test
    fun `a declared entry and variant open the dialog`() {
        // Seed the entry's UI state deterministically: the startup sweep is
        // asynchronous, and this test pins the handle, not the sweep.
        viewModel.showDeleteDialog("whisper", "turbo")
        viewModel.dismissDeleteDialog("whisper")
        assertTrue(DialogSpiBridge.openDeleteConfirm!!.invoke("whisper", "turbo"))
        val state = DialogSpiBridge.deleteConfirm!!.invoke()!!
        assertTrue(state.getBoolean("open"))
        assertEquals("whisper", state.getString("entryId"))
        assertEquals("turbo", state.getString("variantName"))
    }

    @Test
    fun `an unknown entry refuses without arming any dialog`() {
        assertFalse(DialogSpiBridge.openDeleteConfirm!!.invoke("nonesiste", "x"))
        assertFalse(DialogSpiBridge.deleteConfirm!!.invoke()!!.getBoolean("open"))
    }

    @Test
    fun `a variant the entry does not offer refuses without arming any dialog`() {
        viewModel.showDeleteDialog("whisper", "turbo")
        viewModel.dismissDeleteDialog("whisper")
        assertFalse(DialogSpiBridge.openDeleteConfirm!!.invoke("whisper", "nope"))
        assertFalse(DialogSpiBridge.deleteConfirm!!.invoke()!!.getBoolean("open"))
    }
}
