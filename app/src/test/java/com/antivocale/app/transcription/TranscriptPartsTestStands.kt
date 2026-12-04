package com.antivocale.app.transcription

import io.mockk.coEvery
import io.mockk.mockk

/**
 * TASK-1122 (GH #190): the parts seam's shared test stand-in for suites
 * that build [TranscriptionOrchestrator] by hand. A bare relaxed mock
 * would swallow the terminal landing (withLandedText answers Unit without
 * invoking the row write, and every landing assertion dies), so the stub
 * routes the landing through the inline arm: (full text, flag = 0, row
 * write landed), the exact shape every non-spilling suite exercises. No
 * database involved.
 */
internal fun inlinePartsStoreStandIn(): com.antivocale.app.data.local.TranscriptTextStore =
    mockk(relaxed = true) {
        coEvery { withLandedText(any(), any(), any()) } coAnswers {
            thirdArg<suspend (String, Boolean) -> Boolean>().invoke(secondArg(), false)
        }
    }
