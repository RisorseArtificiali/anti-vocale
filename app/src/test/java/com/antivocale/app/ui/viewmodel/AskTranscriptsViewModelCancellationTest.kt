package com.antivocale.app.ui.viewmodel

import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.data.local.TranscriptTextStore
import com.antivocale.app.manager.LlmManager
import com.antivocale.app.testing.await
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/**
 * TASK-1311 AC#2 pin: the Ask arm's generic catch (the site the IDE's
 * SuppressedCancellationException inspection flags) folded a cancellation
 * into AskState.Error. The concrete cancel path is [AskTranscriptsViewModel.reset]:
 * it cancels the job and sets Idle, and the old catch ran afterwards on the
 * cancelled job, overwriting Idle with Error (a bare JobCancellationException
 * carries a null message, so the user read "unknown error"). The fix
 * rethrows before the generic arm, exactly like the backup arms' discipline.
 *
 * The wait bounds on the job SETTLING through [AskTranscriptsViewModel.askJobForTest],
 * not on a wall-clock window: the fold runs synchronously in the same
 * coroutine before the job completes, so a settled job with the state
 * untouched at Generating proves the suppression, and a slow RED can never
 * read as a green (the failure mode a fixed 2s deadline had).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AskTranscriptsViewModelCancellationTest : ViewModelTeardownTest() {

    private val testDispatcher = StandardTestDispatcher()

    private fun logEntity() = LogEntity(
        id = "t1", timestamp = 1_700_000_000_000L, taskId = "t1", type = "", status = "",
        result = "ciao da Marco e Anna", senderName = null,
    )

    private fun viewModel(
        generateThrows: Throwable,
    ): AskTranscriptsViewModel {
        val preferencesManager = mockk<PreferencesManager> {
            every { modelPath } returns MutableStateFlow("/models/gemma.task")
        }
        val llmManager = mockk<LlmManager> {
            every { initialize(any(), any()) } returns Result.success(Unit)
            coEvery { generateText(any()) } throws generateThrows
        }
        val transcriptTextStore = mockk<TranscriptTextStore> {
            coEvery { reassembledRows(any()) } returns listOf(logEntity())
        }
        return register(
            AskTranscriptsViewModel(
                logDao = mockk<LogDao>(relaxed = true),
                preferencesManager = preferencesManager,
                llmManager = llmManager,
                transcriptTextStore = transcriptTextStore,
                appContext = mockk(relaxed = true),
            )
        )
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @Test
    fun `a cancellation during generation propagates instead of reporting an error`() = runTest(testDispatcher) {
        val viewModel = viewModel(CancellationException("scope cancelled mid-generation"))

        viewModel.ask("what did Marco say")
        await("the generation started") {
            viewModel.state.value is AskTranscriptsViewModel.AskState.Generating
        }
        await("the ask job settled") { viewModel.askJobForTest?.isCompleted == true }

        assertFalse("a cancelled generation reports no Error",
            viewModel.state.value is AskTranscriptsViewModel.AskState.Error)
        assertEquals("a cancelled generation leaves the state untouched",
            AskTranscriptsViewModel.AskState.Generating, viewModel.state.value)
    }
}
