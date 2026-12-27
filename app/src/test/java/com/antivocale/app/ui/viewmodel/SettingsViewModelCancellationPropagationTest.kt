package com.antivocale.app.ui.viewmodel

import androidx.lifecycle.viewModelScope
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.testing.await
import com.antivocale.app.ui.theme.ThemeType
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * TASK-1311 AC#1: the three SettingsViewModel arms outside the backup lane
 * (refreshBackgroundKills, saveKeepAliveTimeout, saveThemePreference) must
 * rethrow a CancellationException instead of folding it into a user-facing
 * outcome or a default, the same discipline the backup arms took at
 * TASK-1174 and the runCatching arms at TASK-1137.
 *
 * Seams mirror the backup suite: the kill count rides the hoisted DAO
 * mock, the two savers ride the real FakePreferencesManager write and are
 * cancelled mid-delay (the save lands, then the page-close cancellation
 * fires while the coroutine sits in the 2s success-message delay). The
 * RED before the fix is the fold: 0 kills, or saveSuccess=false plus an
 * errorMessage. The delay never expires here (the shared await loop only
 * advances runCurrent), so the cancelled-scope branch is the only one the
 * cancellation can take.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelCancellationPropagationTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var harness: SettingsViewModelTestHelper
    private lateinit var logDao: LogDao
    private lateinit var viewModel: SettingsViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        logDao = mockk(relaxed = true)
        harness = register(SettingsViewModelTestHelper(logDao = logDao))
        viewModel = harness.viewModel
    }

    @Test
    fun `a cancellation in the kill count propagates instead of reporting 0 kills`() = runTest(testDispatcher) {
        // A first refresh with a live DAO lands a real count, so the
        // cancelled second refresh has a non-fold value to preserve.
        coEvery { logDao.countInterruptedSince(any()) } returns 7
        viewModel.refreshBackgroundKills()
        await("the first kill count landed") { viewModel.backgroundKills.value == 7 }

        coEvery { logDao.countInterruptedSince(any()) } throws
            CancellationException("scope cancelled mid-count")
        viewModel.refreshBackgroundKills()
        runCurrent()

        assertEquals("a cancelled count keeps the last real count",
            7, viewModel.backgroundKills.value)
    }

    @Test
    fun `a cancellation during the keep-alive save propagates instead of reporting an error`() = runTest(testDispatcher) {
        viewModel.saveKeepAliveTimeout(5)
        await("the save landed") { viewModel.uiState.value.saveSuccess == true }

        // The page closing mid-save: the cancellation fires while the
        // coroutine sits in the 2s success-message delay, inside the try.
        viewModel.viewModelScope.cancel()
        runCurrent()

        assertTrue("a cancelled save keeps the success it already delivered",
            viewModel.uiState.value.saveSuccess == true)
        assertNull("a cancelled scope reports no error message",
            viewModel.uiState.value.errorMessage)
    }

    @Test
    fun `a cancellation during the theme save propagates instead of reporting an error`() = runTest(testDispatcher) {
        viewModel.saveThemePreference(ThemeType.TELEGRAM)
        await("the save landed") { viewModel.uiState.value.saveSuccess == true }

        viewModel.viewModelScope.cancel()
        runCurrent()

        assertTrue("a cancelled save keeps the success it already delivered",
            viewModel.uiState.value.saveSuccess == true)
        assertNull("a cancelled scope reports no error message",
            viewModel.uiState.value.errorMessage)
    }
}
