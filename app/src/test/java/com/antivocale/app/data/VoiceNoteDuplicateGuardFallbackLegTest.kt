package com.antivocale.app.data

import com.antivocale.app.data.local.LogDao
import com.antivocale.app.transcription.TranscriptionOrchestrator
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * TASK-1409 B2-fix2 (rule A): the duplicate guard's fallback leg. The leg
 * recognizes a row the TINYASR request itself would deliver the same way
 * (the rerun its funnel performs), and ONLY then: an explicit share to
 * Whisper of a note the fallback once delivered is a genuine
 * re-transcribe request, never a duplicate. The old hash-only comparison
 * flagged it and pointed the user at the old row instead of their ask.
 */
class VoiceNoteDuplicateGuardFallbackLegTest {

    private val logDao = mockk<LogDao>(relaxed = true)
    private val orchestrator = mockk<TranscriptionOrchestrator>(relaxed = true)

    private fun stubNames(defaultName: String, tinyasrName: String) {
        coEvery { orchestrator.displayNameForRequest(any(), any()) } coAnswers {
            if (secondArg<String>() == "tinyasr") tinyasrName else defaultName
        }
        // /simplify round: the guard keys the requested engine on the ID,
        // never the display name.
        coEvery { orchestrator.backendIdForRequest(any()) } coAnswers {
            firstArg<String?>() ?: "whisper"
        }
    }

    private fun stubFallbackRow() {
        coEvery { logDao.findTaskIdByContentHashAndModel(any(), any()) } returns null
        coEvery { logDao.findFallbackRowByContentHash(any()) } returns
            LogDao.FallbackRowByHash(taskId = "old-fallback-row", modelName = "TinyASR (el)")
    }

    @Test
    fun `the fallback row is recognized when the request rides tinyasr`() = runTest {
        stubNames(defaultName = "Whisper small", tinyasrName = "TinyASR (el)")
        stubFallbackRow()
        val guard = VoiceNoteDuplicateGuard(logDao)

        assertNotNull("the tinyasr request sees its own fallback row",
            guard.lookup(mockk(relaxed = true), orchestrator, "hash", backendOverride = "tinyasr"))
    }

    @Test
    fun `an explicit whisper share is never the fallback row's duplicate`() = runTest {
        stubNames(defaultName = "Whisper small", tinyasrName = "TinyASR (el)")
        stubFallbackRow()
        val guard = VoiceNoteDuplicateGuard(logDao)

        assertNull("the explicit whisper ask re-transcribes",
            guard.lookup(mockk(relaxed = true), orchestrator, "hash", backendOverride = "whisper"))
        assertNull("an unpinned request on a non-tinyasr default re-transcribes too",
            guard.lookup(mockk(relaxed = true), orchestrator, "hash", backendOverride = null))
    }
}
