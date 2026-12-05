package com.antivocale.app.ui.viewmodel

import com.antivocale.app.data.PreferencesManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

fun stubPreferencesManager(): PreferencesManager = mockk(relaxed = true) {
    every { swipeActionMode } returns flowOf("delete")
    // TASK-1129: the pre-copy gate reads this selection; blank (auto)
    // resolves no descriptor, so the gate is null unless a test stubs a
    // real backend id here.
    every { transcriptionBackend } returns MutableStateFlow("")
    every { partialTranscriptionText } returns flowOf(null)
    every { groupLogsByConversation } returns flowOf(true)
    every { vadEnabled } returns flowOf(false)
    every { vadAdvisoryDismissed } returns flowOf(false)
}
