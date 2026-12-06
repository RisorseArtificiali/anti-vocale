package com.antivocale.app.ui.viewmodel

import com.antivocale.app.data.PreferencesManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

/**
 * The one mockk PreferencesManager stub for LogsViewModel suites (the
 * Model and Settings suites use their own FakePreferencesManager, a real
 * implementation that cannot develop this trap). Never hand-roll a bare
 * `mockk(relaxed = true)` in its place: a relaxed mock's Flow properties
 * complete empty, the LogsViewModel init probe's
 * `partialTranscriptionText.first()` then throws NoSuchElementException,
 * and the uncaught exception surfaces in the NEXT test class's runTest as
 * UncaughtExceptionsBeforeTest (the TASK-960 leak family). Override single
 * properties after the call (`every { stub.x } returns ...`); the
 * transcriptionBackend default below is the documented extension point.
 * The partial-transcription pair must move together: overriding the text
 * to a non-null flow makes the init probe read the timestamp too, so it
 * is stubbed here for the same reason.
 */
fun stubPreferencesManager(): PreferencesManager = mockk(relaxed = true) {
    every { swipeActionMode } returns flowOf("delete")
    // TASK-1129: the pre-copy gate reads this selection; blank (auto)
    // resolves no descriptor, so the gate is null unless a test stubs a
    // real backend id here.
    every { transcriptionBackend } returns MutableStateFlow("")
    every { partialTranscriptionText } returns flowOf(null)
    // TASK-1133: the probe reads the timestamp FIRST; a null here is the
    // deterministic "no seed" for every suite that does not stub one.
    every { partialTranscriptionTimestamp } returns flowOf(null)
    every { groupLogsByConversation } returns flowOf(true)
    every { vadEnabled } returns flowOf(false)
    every { vadAdvisoryDismissed } returns flowOf(false)
    // Read with a throwing .first() by the long-audio gate; a real flow
    // keeps that arm out of the trap too.
    every { speakerLabelsEnabled } returns flowOf(false)
}
