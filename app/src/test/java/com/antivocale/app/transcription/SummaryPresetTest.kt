package com.antivocale.app.transcription

import com.antivocale.app.transcription.SummaryPolicy.instructionLadder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-993: the preset ladder resolution. These tests pin the three
 * contracts the summary pass depends on: the preset's primary instruction,
 * the TASK-498 fallback (a failing primary attempt degrades to the
 * built-in recap, never a caption), and KEY TRUTH: the stored preset key
 * decides, a prompt under a non-custom preset is dormant text (legacy
 * states are promoted to custom by the one-shot reconcile migration, NOT
 * by runtime arbitration - do not reintroduce a prompt-over-key rule).
 */
class SummaryPresetTest {

    private val builtIn = "BUILT_IN"
    private val items = "ITEMS_PROMPT"
    private val minutes = "MINUTES_PROMPT"
    private val clean = "CLEAN_PROMPT"

    /** One-line call shape: the trailing built-in triple never varies. */
    private fun ladder(key: String?, prompt: String = "") =
        instructionLadder(key, prompt, builtIn, items, minutes, clean)

    @Test
    fun `default preset runs the built-in once`() {
        assertEquals(listOf(builtIn), ladder("summary"))
    }

    @Test
    fun `unknown preset key falls back to the built-in`() {
        assertEquals(listOf(builtIn), ladder("garbage"))
        assertEquals(listOf(builtIn), ladder(null))
    }

    @Test
    fun `action items and minutes presets ladder to the built-in fallback`() {
        assertEquals(listOf(items, builtIn), ladder("action_items"))
        assertEquals(listOf(minutes, builtIn), ladder("meeting_minutes"))
    }

    @Test
    fun `clean text preset ladders to the built-in fallback`() {
        // TASK-1165: the anti-rambling cleanup is a primary instruction
        // like the other built-ins; a failing attempt degrades to the
        // recap, never a caption.
        assertEquals(listOf(clean, builtIn), ladder("clean_text"))
    }

    @Test
    fun `a stored prompt is dormant under a non-custom preset`() {
        // Key-truth (TASK-993 review round): the preset key decides; a
        // non-blank prompt left over under a non-custom preset must NOT
        // hijack the pass (legacy states are promoted to custom by the
        // one-shot reconcile, not by runtime arbitration).
        assertEquals(listOf(items, builtIn), ladder("action_items", "MY_PROMPT"))
    }

    @Test
    fun `custom preset with blank prompt degrades to the built-in`() {
        assertEquals(listOf(builtIn), ladder("custom"))
        assertEquals(listOf(builtIn), ladder("custom", "   "))
    }

    @Test
    fun `a custom prompt identical to the built-in runs once`() {
        assertEquals(listOf(builtIn), ladder("custom", builtIn))
    }

    // TASK-1165: the preset-aware guards. A cleanup is a near-copy, so a
    // paraphrase below the coverage floor is rejected; recap presets keep
    // the recap contract unchanged.
    @Test
    fun `clean text guard demands coverage and recap presets do not`() {
        val transcript = "x".repeat(1000)
        val cleaned = "y".repeat(600)   // 0.6x: a legitimate aggressive cleanup
        val paraphrase = "z".repeat(300) // 0.3x: a summary, not a cleanup
        assertTrue(SummaryPolicy.acceptableForPreset("clean_text", cleaned, transcript))
        assertFalse(SummaryPolicy.acceptableForPreset("clean_text", paraphrase, transcript))
        assertFalse(SummaryPolicy.acceptableForPreset("clean_text", "short", transcript))
        // The recap presets admit the paraphrase length class (their own
        // contract) and reject only the over-1.2x rewrite.
        assertTrue(SummaryPolicy.acceptableForPreset("summary", paraphrase, transcript))
        assertFalse(SummaryPolicy.acceptableForPreset("summary", "w".repeat(1300), transcript))
    }
}
