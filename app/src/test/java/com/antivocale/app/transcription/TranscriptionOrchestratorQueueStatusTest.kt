package com.antivocale.app.transcription

import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.toLogEntry
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/**
 * Queue-state logging contract (GH #51): a request must be visible in the log
 * from the moment it enters the queue (QUEUED, inserted by logQueued), and be
 * promoted to PROCESSING by a DAO-level transition when work starts. The SQL
 * transitions themselves are pinned by LogDaoStatusTransitionTest.
 */
class TranscriptionOrchestratorQueueStatusTest {

    private fun orchestrator(logDao: LogDao): TranscriptionOrchestrator =
        TranscriptionOrchestrator(
            preferencesManager = mockk(relaxed = true),
            logDao = logDao,
            transcriptionCalibrator = mockk(relaxed = true),
            backendManager = mockk(relaxed = true),
            audioPreprocessor = mockk<AudioPreprocessor>(),
            llmManager = io.mockk.mockk(relaxed = true),
            backendRegistry = staticRegistry(),
            shareTargetManager = mockk(relaxed = true),
            shareShortcutManager = mockk(relaxed = true),
            externalModelStore = mockk(relaxed = true),
            // TASK-675: never reached here (logQueued only), real instance
            // keeps the construction honest anyway.
            silentModelDemoter = SilentModelDemoter(com.antivocale.app.data.FakePreferencesManager()),
            // TASK-679: never reached here either, same honesty rule.
            oomBreadcrumbRecorder = OomBreadcrumbRecorder(
                mockk(relaxed = true), mockk(relaxed = true),
                mockk(relaxed = true), staticRegistry()),
            // TASK-670: never reached here (logQueued only), same rule.
            speakerIdentityStore = com.antivocale.app.transcription.diarization.SpeakerIdentityStore(
                java.nio.file.Files.createTempDirectory("speaker-ids").toFile()),
            // TASK-1037: relaxed session store (logQueued-only here); null
            // getSession or logQueued's resume skip would eat the insert.
            sessionDao = io.mockk.mockk<com.antivocale.app.data.local.SessionDao>(relaxed = true) {
                io.mockk.coEvery { getSession(any()) } returns null
            },
            // TASK-1122: parts seam, inline arm (logQueued-only here).
            transcriptTextStore = inlinePartsStoreStandIn(),
        )

    @Test
    fun `logQueued inserts a QUEUED entry with the request metadata`() = runTest {
        val logDao = mockk<LogDao>(relaxed = true)
        val orchestrator = orchestrator(logDao)

        orchestrator.logQueued(
            taskId = "task-1",
            requestType = "audio",
            prompt = "prompt",
            filePath = "/tmp/a.wav",
            sourcePackageName = "com.whatsapp",
        )

        val entitySlot = slot<com.antivocale.app.data.local.LogEntity>()
        coVerify { logDao.insert(capture(entitySlot)) }
        val inserted = entitySlot.captured.toLogEntry()
        assertEquals(com.antivocale.app.ui.viewmodel.LogEntry.Status.QUEUED, inserted.status)
        assertEquals("task-1", inserted.taskId)
        assertEquals(com.antivocale.app.ui.viewmodel.LogEntry.Type.AUDIO, inserted.type)
        assertEquals("/tmp/a.wav", inserted.filePath)
        assertEquals("com.whatsapp", inserted.sourcePackageName)
    }

    @Test
    fun `logQueued carries the origin timestamp through to the row`() = runTest {
        // TASK-1040: the original-message moment rides the insert verbatim;
        // absent input stays null (never the enqueue time, never the
        // staged copy's time). TASK-1316: the day-only flag rides beside
        // it (a day-only moment must not render as midnight on the row).
        val logDao = mockk<LogDao>(relaxed = true)
        val orchestrator = orchestrator(logDao)

        orchestrator.logQueued(
            taskId = "task-origin",
            requestType = "audio",
            filePath = "/tmp/a.wav",
            originTimestampMs = 1_789_999_000_000L,
        )
        orchestrator.logQueued(
            taskId = "task-day-only",
            requestType = "audio",
            originTimestampMs = 1_765_253_760_000L,
            originDayOnly = true,
        )
        orchestrator.logQueued(taskId = "task-no-origin", requestType = "audio")

        val inserts = mutableListOf<com.antivocale.app.data.local.LogEntity>()
        coVerify(exactly = 3) { logDao.insert(capture(inserts)) }
        val originRow = inserts.first { it.taskId == "task-origin" }
        assertEquals(1_789_999_000_000L, originRow.originTimestampMs)
        assertFalse(originRow.originDayOnly)
        val dayOnlyRow = inserts.first { it.taskId == "task-day-only" }
        assertEquals(1_765_253_760_000L, dayOnlyRow.originTimestampMs)
        assertTrue(dayOnlyRow.originDayOnly)
        val noOriginRow = inserts.first { it.taskId == "task-no-origin" }
        assertNull(noOriginRow.originTimestampMs)
        assertFalse(noOriginRow.originDayOnly)
    }

    @Test
    fun `logQueued maps subtitles to AUDIO and everything else to TEXT`() = runTest {
        val logDao = mockk<LogDao>(relaxed = true)
        val orchestrator = orchestrator(logDao)

        orchestrator.logQueued(taskId = "t-sub", requestType = "subtitles")
        orchestrator.logQueued(taskId = "t-txt", requestType = "text")
        // TASK-677: a handed subtitle file is TEXT, not AUDIO: the row must
        // never offer re-transcribe (there is no audio to decode), which the
        // Type.AUDIO gate on that action would.
        orchestrator.logQueued(taskId = "t-imp", requestType = "subtitle_import")

        val inserts = mutableListOf<com.antivocale.app.data.local.LogEntity>()
        coVerify(exactly = 3) { logDao.insert(capture(inserts)) }
        assertEquals(
            listOf("AUDIO", "TEXT", "TEXT"),
            inserts.map { it.type },
        )
    }

    @Test
    fun `markProcessing delegates to the DAO promotion, never inserts or rewrites the row`() = runTest {
        val logDao = mockk<LogDao>(relaxed = true)
        val orchestrator = orchestrator(logDao)

        orchestrator.markProcessing("task-1")

        // Update-only by design: the single insert point is logQueued, so this
        // racing the enqueue write cannot duplicate the row, and an entry the
        // user deleted mid-flight stays deleted.
        coVerify(exactly = 1) { logDao.promoteToProcessing("task-1") }
        coVerify(exactly = 0) { logDao.insert(any()) }
        coVerify(exactly = 0) { logDao.update(any()) }
    }
}
