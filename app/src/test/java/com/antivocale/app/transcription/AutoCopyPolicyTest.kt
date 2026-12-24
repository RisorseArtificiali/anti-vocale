package com.antivocale.app.transcription

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1220: pins the GLOBAL-WINS three-state truth table of
 * [AutoCopyPolicy] (maintainer decision 2026-12-23).
 */
class AutoCopyPolicyTest {

    @Test
    fun `global never touched keeps the per-app toggle in charge`() {
        // The key-absent arm: today's pre-TASK-1220 behavior (copy iff per-app
        // ON); perApp is false both for an OFF app and for a transcription with
        // no source app, so this cell also pins the no-source-app shape.
        assertTrue(AutoCopyPolicy.shouldCopy(globalExplicit = null, perApp = true))
        assertFalse(AutoCopyPolicy.shouldCopy(globalExplicit = null, perApp = false))
    }

    @Test
    fun `global explicitly ON copies whatever the per-app toggle says`() {
        assertTrue(AutoCopyPolicy.shouldCopy(globalExplicit = true, perApp = true))
        assertTrue(AutoCopyPolicy.shouldCopy(globalExplicit = true, perApp = false))
    }

    @Test
    fun `global explicitly OFF blocks every copy`() {
        // The residue the old OR gate left behind: a per-app ON must NOT
        // defeat an explicit global OFF (AC #2).
        assertFalse(AutoCopyPolicy.shouldCopy(globalExplicit = false, perApp = true))
        assertFalse(AutoCopyPolicy.shouldCopy(globalExplicit = false, perApp = false))
    }
}
