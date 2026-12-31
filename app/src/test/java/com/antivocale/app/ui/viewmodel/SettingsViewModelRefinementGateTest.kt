package com.antivocale.app.ui.viewmodel

import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.testing.await
import com.antivocale.app.transcription.SherpaModelManager
import io.mockk.coEvery
import io.mockk.mockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * TASK-932 (GH #176): the two-pass toggle's availability gate. ANY two
 * installed models pair (the streaming entry is no longer required); the
 * toggle unlocks when a fast arm resolves, which by the probe's exclusion
 * of the accurate side (the pin, else the selected backend) is always a
 * second model besides the refinement target. The resolution itself is the
 * shared owner's (SherpaModelManager.installedFastEntryId, covered by
 * ModelManagerCatalogTest); here it is stubbed so the gate's own logic is
 * isolated.
 *
 * The gate combine launches on the real Dispatchers.Default (the
 * TASK-603 F6 block it replaced launched there too), so the settled state
 * is polled with the shared com.antivocale.app.testing.await. Every
 * predicate names the state that proves the combine actually ran (the
 * gate's initial value is the same false/null a locked gate reports).
 *
 * TASK-1271 closed the mid-publication window: the gate previously
 * published three sibling StateFlows sequentially on that collector, so
 * a reader keyed on the fast arm could pass INSIDE an emission and read
 * the still-locked availability (CI run 51657234311 failed the
 * post-await assert in 0.118s, not an await timeout); it now owns ONE
 * snapshot published in a single assignment (documented on the
 * ViewModel's refinementGate).
 *
 * TASK-1285: the atomic snapshot does NOT close every way an await can
 * pass early, because the assertion that follows reads the CURRENT
 * snapshot, not the one the predicate passed on. The combine still
 * publishes intermediate emissions computed against inputs of mixed
 * freshness: the installed-set input is a cold two-stage combine
 * (ActiveModelRepository.installedBackendsFlow) whose delivery can lag
 * the pin's StateFlow write, and the per-arguments probe stub resolves
 * the arm without consulting the installed set, so the gate can publish
 * a snapshot with the arm resolved and available=false computed against
 * the installed set's pre-write value (observed 2026-12-25 with emission
 * logging in the pin test, one emission before the settle; the red after
 * the atomic snapshot is that emission passing an arm-only await, while
 * the earlier CI red on e5c6baee is consistent with it as with the
 * sibling window that run still carried, the two not distinguishable
 * after the fact). SettingsTab renders that transient
 * identically to the locked default (the dynamic description, the
 * enabled and the checked states all require available), so the app
 * never shows a distinct intermediate: the fix is the test shape, where
 * every predicate names EVERYTHING the assertions that follow read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelRefinementGateTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()
    private val externalRecords = MutableStateFlow<List<ExternalModelRecord>>(emptyList())
    private lateinit var harness: SettingsViewModelTestHelper
    private lateinit var fakePrefs: FakePreferencesManager
    private lateinit var viewModel: SettingsViewModel

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        // TASK-945: the mock lives for the whole class, not per test body.
        // The ViewModel's combine coroutines hop to the real Default
        // dispatcher, so a refresh can still be in flight when a test
        // returns; unmocking inside the body let that late call hit the
        // real installedFastEntryId on fake /models paths, and the uncaught
        // exception was attributed to the NEXT test (the shifting
        // UncaughtExceptionsBeforeTest victims on CI).
        mockkObject(SherpaModelManager.Companion)
        harness = register(SettingsViewModelTestHelper(externalRecords = externalRecords))
        fakePrefs = harness.fakePrefs
        viewModel = harness.viewModel
    }

    /** Installs two built-in models through the saved-path preference. */
    private fun installTwoBackends() {
        fakePrefs._sherpaModelPath("sherpa-onnx").value = "/models/parakeet"
        fakePrefs._sherpaModelPath("whisper").value = "/models/whisper"
    }

    @Test
    fun `two installed backends with a distinct fast arm unlock the toggle`() = runTest {
        coEvery { SherpaModelManager.installedFastEntryId(any(), any(), any<com.antivocale.app.data.PreferencesManager>()) } returns "whisper"
        installTwoBackends()
        fakePrefs._transcriptionBackend.value = "sherpa-onnx"
        await("the gate to unlock on the whisper arm") {
            viewModel.refinementGate.value.let { it.fastBackendId == "whisper" && it.available }
        }
        assertTrue(viewModel.refinementGate.value.available)
        assertEquals("whisper", viewModel.refinementGate.value.fastBackendId)
    }

    @Test
    fun `a single installed backend keeps the toggle locked`() = runTest {
        // The only install IS the accurate side, so the exclusion-aware
        // probe finds nothing left and answers null (the real manager's
        // behavior for this shape).
        coEvery { SherpaModelManager.installedFastEntryId(any(), "whisper", any<com.antivocale.app.data.PreferencesManager>()) } returns null
        fakePrefs._sherpaModelPath("whisper").value = "/models/whisper"
        fakePrefs._transcriptionBackend.value = "whisper"
        await("the locked gate to settle with no fast arm") {
            // Naming the emission's target, not just the locked defaults:
            // the initial snapshot IS this locked triple, so a
            // defaults-only predicate stays green with the collector dead
            // (review 2026-12-24).
            viewModel.refinementGate.value.let {
                it.refinementTargetBackendId == "whisper" && it.fastBackendId == null && !it.available
            }
        }
        assertFalse(viewModel.refinementGate.value.available)
    }

    @Test
    fun `gh 176 - the selected backend is excluded from the fast arm so two installed models unlock the toggle`() = runTest {
        // The probe answers ONLY the exclusion of the selected backend:
        // the gate must pass the accurate side, and with parakeet
        // selected plus whisper installed the arm is whisper (the
        // pre-fix gate compared fast != selected instead and locked).
        coEvery {
            SherpaModelManager.installedFastEntryId(any(), "sherpa-onnx", any<com.antivocale.app.data.PreferencesManager>())
        } returns "whisper"
        installTwoBackends()
        fakePrefs._transcriptionBackend.value = "sherpa-onnx"
        await("the gate to unlock on the whisper arm beside the selected parakeet") {
            viewModel.refinementGate.value.let { it.fastBackendId == "whisper" && it.available }
        }
        assertTrue(viewModel.refinementGate.value.available)
    }

    @Test
    fun `streaming selected still unlocks and the fast arm resolves to the smallest other install`() = runTest {
        coEvery {
            SherpaModelManager.installedFastEntryId(any(), "nemotron-streaming", any<com.antivocale.app.data.PreferencesManager>())
        } returns "whisper"
        installTwoBackends()
        fakePrefs._transcriptionBackend.value = "nemotron-streaming"
        await("the gate to unlock on the whisper arm under the streaming target") {
            viewModel.refinementGate.value.let { it.fastBackendId == "whisper" && it.available }
        }
        assertTrue(viewModel.refinementGate.value.available)
        assertEquals("whisper", viewModel.refinementGate.value.fastBackendId)
    }

    @Test
    fun `pinning the only other model keeps the gate consistent with the runtime`() = runTest {
        // The pin becomes the accurate side, so the exclusion is the
        // PIN (not the selection): the probe excludes whisper and the
        // smallest other install, parakeet, is the fast arm.
        coEvery { SherpaModelManager.installedFastEntryId(any(), "whisper", any<com.antivocale.app.data.PreferencesManager>()) } returns
            "sherpa-onnx"
        installTwoBackends()
        fakePrefs._transcriptionBackend.value = "sherpa-onnx"
        fakePrefs._refinementModelBackendId.value = "whisper"
        await("the pinned gate to unlock on the sherpa-onnx arm") {
            viewModel.refinementGate.value.let { it.fastBackendId == "sherpa-onnx" && it.available }
        }
        assertTrue(viewModel.refinementGate.value.available)
        assertEquals("sherpa-onnx", viewModel.refinementGate.value.fastBackendId)
    }

    @Test
    fun `a stale pin keeps the toggle locked even when a fast arm resolves`() = runTest {
        // The pin names a model that was deleted after pinning: the probe
        // still finds a fast arm besides it, but the accurate side itself
        // is unusable and every run would degrade to SKIP_REFINE_LOAD_FAILED,
        // so the gate locks on the pin, not on the arm.
        coEvery { SherpaModelManager.installedFastEntryId(any(), "gigaam", any<com.antivocale.app.data.PreferencesManager>()) } returns
            "whisper"
        fakePrefs._sherpaModelPath("whisper").value = "/models/whisper"
        fakePrefs._transcriptionBackend.value = "whisper"
        fakePrefs._refinementModelBackendId.value = "gigaam"
        await("the fast arm to resolve while the stale pin holds the gate") {
            viewModel.refinementGate.value.let { it.fastBackendId == "whisper" && !it.available }
        }
        assertEquals("whisper", viewModel.refinementGate.value.fastBackendId)
        assertFalse(viewModel.refinementGate.value.available)
    }

    @Test
    fun `losing the fast arm re-locks the toggle and publishes null`() = runTest {
        coEvery { SherpaModelManager.installedFastEntryId(any(), any(), any<com.antivocale.app.data.PreferencesManager>()) } returns "whisper"
        installTwoBackends()
        fakePrefs._transcriptionBackend.value = "sherpa-onnx"
        await("the toggle to unlock") { viewModel.refinementGate.value.available }
        assertTrue(viewModel.refinementGate.value.available)

        // The uninstall shape: the resolution goes away, a backend
        // switch forces the next combine emission, and the gate locks.
        coEvery { SherpaModelManager.installedFastEntryId(any(), any(), any<com.antivocale.app.data.PreferencesManager>()) } returns null
        fakePrefs._transcriptionBackend.value = "qwen3-asr"
        await("the fast arm to clear after the uninstall shape") {
            viewModel.refinementGate.value.let { it.fastBackendId == null && !it.available }
        }
        assertFalse(viewModel.refinementGate.value.available)
        assertNull(viewModel.refinementGate.value.fastBackendId)
    }

    @Test
    fun `the arm can resolve while the gate stays locked so predicates name the whole snapshot`() = runTest {
        // TASK-1285's mechanism pin, forced deterministically: with the
        // pin naming a model whose install has not landed, the SETTLED
        // gate is arm-resolved AND locked (available=false beside a
        // resolved arm). The 2026-12-25 red latched onto the same
        // emission shape transiently because the installed-set input's
        // cold two-stage combine lagged the pin's write; an arm-only
        // predicate passes on that snapshot, and nothing guarantees the
        // assertions read a later one (the red's assert read exactly
        // it), so the predicate names everything the assertions read.
        // The specific stub must stay registered AFTER the catch-all:
        // mockk serves the LAST matching stub, so reordering (or
        // dropping the catch-all) leaves the whisper-accurate call
        // answered by the wrong one.
        coEvery { SherpaModelManager.installedFastEntryId(any(), any(), any<com.antivocale.app.data.PreferencesManager>()) } returns null
        coEvery { SherpaModelManager.installedFastEntryId(any(), "whisper", any<com.antivocale.app.data.PreferencesManager>()) } returns
            "sherpa-onnx"
        fakePrefs._transcriptionBackend.value = "sherpa-onnx"
        fakePrefs._refinementModelBackendId.value = "whisper"
        await("the arm to resolve while the uninstalled pin keeps the gate locked") {
            viewModel.refinementGate.value.let { it.fastBackendId == "sherpa-onnx" && !it.available }
        }
        // The install lands and the SAME arm resolves into an unlocked
        // snapshot; the predicate names both fields, so the assertions
        // read the emission the await pinned.
        fakePrefs._sherpaModelPath("whisper").value = "/models/whisper"
        await("the installed pin to unlock the gate") {
            viewModel.refinementGate.value.let { it.fastBackendId == "sherpa-onnx" && it.available }
        }
        assertTrue(viewModel.refinementGate.value.available)
        assertEquals("sherpa-onnx", viewModel.refinementGate.value.fastBackendId)
    }

    @Test
    fun `changing the transcription language re-probes the fast arm`() = runTest {
        // TASK-1409 A3: the TinyASR eligibility rides the resolved language
        // preference (tinyasrFastArmEligible), so the gate's combine must
        // hear the language too. The stub mirrors the real rule: the pack
        // serves the pin 'it' only; any other resolution locks the gate.
        coEvery { SherpaModelManager.installedFastEntryId(any(), any(), any<com.antivocale.app.data.PreferencesManager>()) } coAnswers {
            if (thirdArg<com.antivocale.app.data.PreferencesManager>()
                    .transcriptionLanguage.first() == "it") "tinyasr" else null
        }
        installTwoBackends()
        fakePrefs._transcriptionBackend.value = "sherpa-onnx"
        fakePrefs._transcriptionLanguage.value = "it"
        await("the gate to unlock on the tinyasr arm under the italian pin") {
            viewModel.refinementGate.value.let { it.fastBackendId == "tinyasr" && it.available }
        }
        fakePrefs._transcriptionLanguage.value = "de"
        await("the gate to re-probe and lock on the pin the pack does not cover") {
            viewModel.refinementGate.value.fastBackendId == null
        }
        assertFalse(viewModel.refinementGate.value.available)
        assertNull(viewModel.refinementGate.value.fastBackendId)
    }
}
