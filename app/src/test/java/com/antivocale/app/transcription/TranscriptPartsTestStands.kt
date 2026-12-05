package com.antivocale.app.transcription

import io.mockk.coEvery
import io.mockk.mockk

/**
 * TASK-1122 (GH #190): the parts seam's shared test stand-in for suites
 * that build [TranscriptionOrchestrator] by hand. A bare relaxed mock
 * would swallow the terminal landing (withLanded answers Unit without
 * invoking the row write, and every landing assertion dies), so the stub
 * routes the landing through the inline arm: (full text, flag = 0, full
 * cues, cues flag = 0, row write landed), the exact shape every
 * non-spilling suite exercises. No database involved. TASK-1122 increment
 * 2: the stub rides [withLanded], the two-payload entry point production
 * lands through, so suites that capture RunTerminalColumns still see the
 * cues JSON the caller handed in.
 */
internal fun inlinePartsStoreStandIn(): com.antivocale.app.data.local.TranscriptTextStore =
    mockk(relaxed = true) {
        coEvery { withLanded(any(), any(), any(), any()) } coAnswers {
            val text = args[1] as String
            val cues = args[2] as String?
            @Suppress("UNCHECKED_CAST")
            val rowWrite = args[3] as suspend (String, Boolean, String?, Boolean) -> Boolean
            rowWrite(text, false, cues, false)
        }
    }
