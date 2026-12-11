package com.antivocale.app.ui.tabs

import com.antivocale.app.R
import com.antivocale.app.transcription.DualRefinementPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * TASK-1148 (AC#3): the refinement-skip caption contract. The mapping must
 * cover the CANONICAL REFINE_SKIP_TOKENS set exactly (asserted against the
 * policy's own set, so a new REFINE token fails here mechanically instead
 * of rendering silently, the 1058 rule); every caption is a distinct
 * resource; unknown, null, and the deliberately-silent tokens render
 * nothing. The FAST-pass tokens stay uncaptioned on purpose: they describe
 * a degradation to single-model where the delivered text IS the credited
 * model's, so there is no honesty gap to caption.
 */
class HistoryTabRefinementCaptionTest {

    @Test
    fun `the caption mapping covers exactly the canonical refine tokens, one distinct caption each`() {
        val resIds = DualRefinementPolicy.REFINE_SKIP_TOKENS.map { token ->
            refinementSkipCaptionRes(token)
                ?: error("refine token $token renders no caption: a failed refinement would stay silent (the 1058 rule)")
        }
        assertEquals("every caption must be a distinct resource", resIds.size, resIds.toSet().size)
    }

    /**
     * The canonical set cannot drift from the token source: every
     * SKIP_REFINE-prefixed String constant on the policy object must be in
     * REFINE_SKIP_TOKENS, so a new token added without the set (and its
     * caption) fails HERE mechanically (code-review round 2026-12-11: the
     * hand-maintained set was the only guard, and it could forget silently).
     */
    @Test
    fun `the canonical set enumerates every SKIP_REFINE constant on the policy`() {
        val declared = DualRefinementPolicy::class.java.declaredFields
            .filter { it.name.startsWith("SKIP_REFINE") }
            .onEach { it.isAccessible = true }
            .map { it.get(null) as String }
            .toSet()
        assertEquals(
            "REFINE_SKIP_TOKENS must equal every SKIP_REFINE_* constant (a new token needs the set entry AND its caption)",
            declared, DualRefinementPolicy.REFINE_SKIP_TOKENS)
    }

    @Test
    fun `the pinned tokens map to their named captions`() {
        assertEquals(R.string.refinement_skipped_load_failed,
            refinementSkipCaptionRes(DualRefinementPolicy.SKIP_REFINE_LOAD_FAILED))
        assertEquals(R.string.refinement_skipped_inference_failed,
            refinementSkipCaptionRes(DualRefinementPolicy.SKIP_REFINE_INFERENCE_FAILED))
        assertEquals(R.string.refinement_skipped_loop,
            refinementSkipCaptionRes(DualRefinementPolicy.SKIP_REFINE_LOOP))
        assertEquals(R.string.refinement_skipped_collapse,
            refinementSkipCaptionRes(DualRefinementPolicy.SKIP_REFINE_COLLAPSED))
    }

    @Test
    fun `unknown null and non-refine tokens render nothing`() {
        assertNull(refinementSkipCaptionRes(null))
        assertNull(refinementSkipCaptionRes("no_such_token"))
        // The not-refined marker and the fast-pass degradation tokens are
        // deliberately silent: the credit on those rows is honest.
        assertNull(refinementSkipCaptionRes(DualRefinementPolicy.NOT_REFINED))
        assertNull(refinementSkipCaptionRes(DualRefinementPolicy.SKIP_FAST_LOAD_FAILED))
        assertNull(refinementSkipCaptionRes(DualRefinementPolicy.SKIP_FAST_BLANK))
        assertNull(refinementSkipCaptionRes(DualRefinementPolicy.SKIP_FAST_MACHINERY_FAILED))
    }
}
