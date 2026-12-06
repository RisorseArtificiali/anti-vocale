package com.antivocale.app.ui.viewmodel

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.TranscriptTextStore
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.transcription.staticRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1133: the interrupted-run probe reads the seed from the parts store
 * (the text left DataStore; the preferences flow is the read-only legacy
 * fallback for a seed armed by a pre-store build), gates on the timestamp's
 * staleness, and on an offer clears BOTH surfaces (clearing the prefs alone
 * would leave the store's seed re-offering at every init).
 */
@kotlinx.coroutines.ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LogsViewModelRecoveryProbeTest : ViewModelTeardownTest() {

    private lateinit var preferences: PreferencesManager
    private lateinit var partsStore: TranscriptTextStore
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    // A field (not the constructor default) so the harness cancels it.
    private val appScope = register(CoroutineScope(SupervisorJob() + Dispatchers.IO))

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        preferences = stubPreferencesManager()
        partsStore = mockk(relaxed = true)
    }

    /** Stubs in place BEFORE construction: the probe runs in the init. */
    private fun construct() = register(LogsViewModel(
        mockk<TranscriptionBackendManager>(relaxed = true),
        mockk<LogDao>(relaxed = true),
        preferences,
        staticRegistry(),
        mockk(relaxed = true),
        mockk(relaxed = true),
        mockk(relaxed = true),
        mockk(relaxed = true),
        orchestrator = mockk(relaxed = true),
        duplicateGuard = mockk(relaxed = true),
        appScope = appScope,
        transcriptTextStore = partsStore,
    ))

    @Test
    fun `a stale store seed raises the interrupted dialog and clears both surfaces`() = runTest {
        coEvery { partsStore.seedText() } returns "the recovered text"
        every { preferences.partialTranscriptionTimestamp } returns
            flowOf(System.currentTimeMillis() - 60_000)

        val viewModel = construct()

        assertEquals("the recovered text", viewModel.interruptedTranscription.value)
        coVerify(exactly = 1) { partsStore.clearSeed() }
        coVerify(exactly = 1) { preferences.clearPartialTranscriptionState() }
    }

    @Test
    fun `a fresh timestamp leaves the seed alone`() = runTest {
        coEvery { partsStore.seedText() } returns "a live run's seed"
        every { preferences.partialTranscriptionTimestamp } returns
            flowOf(System.currentTimeMillis())

        val viewModel = construct()

        assertNull(viewModel.interruptedTranscription.value)
        coVerify(exactly = 0) { partsStore.clearSeed() }
        coVerify(exactly = 0) { preferences.clearPartialTranscriptionState() }
    }

    @Test
    fun `a legacy preferences seed still offers recovery`() = runTest {
        coEvery { partsStore.seedText() } returns null
        every { preferences.partialTranscriptionText } returns flowOf("legacy armed text")
        every { preferences.partialTranscriptionTimestamp } returns
            flowOf(System.currentTimeMillis() - 60_000)

        val viewModel = construct()

        assertEquals("legacy armed text", viewModel.interruptedTranscription.value)
        coVerify(exactly = 1) { partsStore.clearSeed() }
        coVerify(exactly = 1) { preferences.clearPartialTranscriptionState() }
    }

    @Test
    fun `no seed anywhere offers nothing`() = runTest {
        coEvery { partsStore.seedText() } returns null

        val viewModel = construct()

        assertNull(viewModel.interruptedTranscription.value)
        coVerify(exactly = 0) { partsStore.clearSeed() }
    }
}
