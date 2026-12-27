package com.antivocale.app.data

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.emptyRecordsProvider
import com.antivocale.app.transcription.seedCatalogForTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

/**
 * Family-level sync for the ShareExternal alias (plan v2a, Task 10), against Robolectric's
 * real PackageManager: the component state is read back via getComponentEnabledSetting,
 * no mocking of the package layer. Enabled iff advanced sharing AND a valid record;
 * deleting the last record disables it; the blank-alias skip writes nothing.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ShareTargetManagerExternalTest {

    private lateinit var context: Context
    private lateinit var fake: FakePreferencesManager
    private lateinit var store: ExternalModelStore
    private lateinit var registry: BackendRegistry
    private lateinit var manager: ShareTargetManager

    private lateinit var familyAlias: ComponentName

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        familyAlias = ComponentName(context, "com.antivocale.app.ShareExternal")
        fake = FakePreferencesManager()
        store = ExternalModelStore(fake)
        seedCatalogForTest()
        registry = BackendRegistry(store, emptyRecordsProvider())
    }

    // TASK-738: the manager launches internally; an unconfined test
    // dispatcher on both the scope and the internal launch runs each
    // fire-and-forget body inline inside runTest (the scheduler comes from
    // the TestScope, so the manager is built per test).
    private fun newManager(scheduler: TestCoroutineScheduler): ShareTargetManager {
        val dispatcher = UnconfinedTestDispatcher(scheduler)
        // SupervisorJob mirrors the production @ApplicationScope semantics:
        // one failing sync must not kill the scope for the later fire-and-forgets.
        return ShareTargetManager(
            context, fake, registry, store,
            CoroutineScope(SupervisorJob() + dispatcher), dispatcher,
        )
    }

    private suspend fun addRecord(id: String = "abc123def456", dirPresent: Boolean = true) {
        val dir: File = if (dirPresent) newTempDir("external-record") else File("/gone")
        store.add(
            ExternalModelRecord(
                id = id,
                displayName = "GigaAM v3",
                dir = dir.absolutePath,
                family = ModelFamily.TRANSDUCER,
                modelType = "nemo_transducer",
                languages = listOf("ru"),
                source = ExternalModelSource.LOCAL,
                sourceUrl = null,
                files = emptyMap(),
                sizeBytes = 1L,
                importedAt = 0L,
            )
        )
    }

    private fun familyEnabled(): Boolean =
        context.packageManager.getComponentEnabledSetting(familyAlias) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    /** Every temp dir a test creates, so [deleteTempDirs] can reclaim it
     *  (the simplify round's efficiency pass: the class had no teardown,
     *  so every fixture dir leaked per run). */
    private val tempDirs = mutableListOf<File>()

    private fun newTempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { tempDirs.add(it) }

    @After
    fun deleteTempDirs() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    // ---- TASK-743: a stale saved path keeps its family OUT of the sheet ----

    @Test
    fun `a backend whose saved path points at a deleted dir gets no share alias`() = runTest {
        // The preference holds a path (the family was once used); the dir is
        // gone. Advanced sharing is ON so the STALE PATH is the only thing
        // that can disable the alias (with it off, the gate would pass the
        // test even on the pre-fix code - the discriminating cell).
        fake._advancedSharingEnabled.value = true
        fake._sherpaModelPath("whisper").value = "/gone/whisper-turbo"
        manager = newManager(testScheduler)
        manager.syncAll()

        val state = context.packageManager.getComponentEnabledSetting(
            ComponentName(context, "com.antivocale.app.ShareWhisper"))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, state)
    }

    @Test
    fun `a backend with a real installed dir gets its share alias`() = runTest {
        // advanced sharing must also be on: it is the other gate of the sync.
        fake._advancedSharingEnabled.value = true
        fake._sherpaModelPath("whisper").value =
            newTempDir("whisper-model").absolutePath
        manager = newManager(testScheduler)
        manager.syncAll()

        val state = context.packageManager.getComponentEnabledSetting(
            ComponentName(context, "com.antivocale.app.ShareWhisper"))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, state)
    }

    @Test
    fun `advanced sharing on with one valid record enables the family alias`() = runTest {
        manager = newManager(testScheduler)
        fake._advancedSharingEnabled.value = true
        addRecord(dirPresent = true)

        manager.syncAll()
        advanceUntilIdle()

        assertTrue("family alias must be enabled", familyEnabled())
    }

    @Test
    fun `advanced sharing off disables the family alias even with records`() = runTest {
        manager = newManager(testScheduler)
        fake._advancedSharingEnabled.value = true
        addRecord(dirPresent = true)
        manager.syncAll()
        advanceUntilIdle()
        assertTrue(familyEnabled())

        fake._advancedSharingEnabled.value = false
        manager.setAdvancedSharingEnabled(false)
        advanceUntilIdle()

        assertFalse(familyEnabled())
    }

    @Test
    fun `zero valid records disables the family alias`() = runTest {
        manager = newManager(testScheduler)
        fake._advancedSharingEnabled.value = true
        addRecord(dirPresent = false)   // directory gone: not a valid record

        manager.syncAll()
        advanceUntilIdle()

        assertFalse(familyEnabled())
    }

    @Test
    fun `deleting the last external record disables the family alias`() = runTest {
        manager = newManager(testScheduler)
        fake._advancedSharingEnabled.value = true
        addRecord(dirPresent = true)
        manager.syncAll()
        advanceUntilIdle()
        assertTrue(familyEnabled())

        // The real flow deletes from the store BEFORE notifying the manager.
        store.delete("abc123def456")
        manager.onModelDeleted("external:abc123def456")
        advanceUntilIdle()

        assertFalse(familyEnabled())
    }

    @Test
    fun `no blank-className component is ever written`() = runTest {
        manager = newManager(testScheduler)
        fake._advancedSharingEnabled.value = true
        addRecord(dirPresent = true)

        manager.syncAll()
        advanceUntilIdle()

        val blank = ComponentName(context, "")
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            context.packageManager.getComponentEnabledSetting(blank)
        )
    }

    // ---- TASK-1164 slice 2 (2e): the ShareCohereTranscribe alias ----
    // Enabled iff advanced sharing AND the runner binary AND an installed
    // Cohere bundle (the keyed variant directory every door now writes).
    // The alias state converges at the sync sites every other entry rides
    // (the cold-start sync, download/import completion, the delete arms and
    // the advanced toggle; no entry fires a sync on bare activation).

    private fun cohereAlias() = ComponentName(context, "com.antivocale.app.ShareCohereTranscribe")

    private fun cohereEnabled(): Boolean =
        context.packageManager.getComponentEnabledSetting(cohereAlias()) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    private fun cohereDisabled(): Boolean =
        context.packageManager.getComponentEnabledSetting(cohereAlias()) ==
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED

    /** A UNIQUE native dir per call: the runner-presence cache keys on the
     *  dir path, so a fresh dir forces a fresh probe (no cross-test
     *  poisoning) and creating or skipping the .so drives both arms. */
    private fun nativeDir(withRunner: Boolean): File {
        val dir = newTempDir("cohere-native")
        if (withRunner) File(dir, "libomni_runner.so").createNewFile()
        return dir
    }

    /** The shared arrange for the alias matrix: the advanced gate, the
     *  runner binary and the keyed bundle, one discriminating axis per
     *  parameter, ending in a completed sync (the simplify round
     *  collapsed the five copies). */
    private fun kotlinx.coroutines.test.TestScope.arrangeCohereAlias(
        advanced: Boolean,
        runner: Boolean,
        bundle: Boolean,
    ) {
        fake._advancedSharingEnabled.value = advanced
        context.applicationInfo.nativeLibraryDir = nativeDir(withRunner = runner).absolutePath
        if (bundle) {
            fake._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value =
                newTempDir("cohere-transcribe-nano-it").absolutePath
        }
        manager = newManager(testScheduler)
        manager.syncAll()
        advanceUntilIdle()
    }

    @Test
    fun `the cohere alias arms with advanced sharing, the runner and the keyed bundle`() = runTest {
        arrangeCohereAlias(advanced = true, runner = true, bundle = true)
        assertTrue("advanced + runner + installed bundle must arm the alias", cohereEnabled())
    }

    @Test
    fun `the cohere alias stays off without the runner binary`() = runTest {
        arrangeCohereAlias(advanced = true, runner = false, bundle = true)
        assertTrue("a bundle this build cannot load must not reach the sheet", cohereDisabled())
    }

    @Test
    fun `the cohere alias stays off while advanced sharing is off`() = runTest {
        arrangeCohereAlias(advanced = false, runner = true, bundle = true)
        assertTrue("advanced sharing is the master gate", cohereDisabled())
    }

    @Test
    fun `the cohere alias stays off without an installed bundle`() = runTest {
        arrangeCohereAlias(advanced = true, runner = true, bundle = false)
        assertTrue("no keyed bundle means no share target", cohereDisabled())
    }

    @Test
    fun `the delete arm retires the cohere alias`() = runTest {
        arrangeCohereAlias(advanced = true, runner = true, bundle = true)
        assertTrue(cohereEnabled())

        // The Models-tab delete arm and the orchestrator's no-sibling heal
        // both retire the alias through this entry point.
        manager.onModelDeleted(BuiltInBackendIds.COHERE_TRANSCRIBE)
        advanceUntilIdle()

        assertTrue("a deleted model must not stay selectable", cohereDisabled())
    }
}
