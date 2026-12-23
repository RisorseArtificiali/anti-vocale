package com.antivocale.app.ui

import com.antivocale.app.transcription.DeviceTier

/**
 * TASK-1121: the panel's rendered sizing, one decision per line.
 *
 * [panelThresholdChars] is the History panel THRESHOLD (scrollability,
 * never truncation: since TASK-1034 the panel renders every character).
 * [blockChars] / [blockLines] are the per-block ceilings of the split
 * (CappedTranscriptText's splitForRender), the guard of the 262,143px
 * Constraints class TASK-506 closed.
 */
internal data class RenderSizing(
    val panelThresholdChars: Int,
    val blockChars: Int,
    val blockLines: Int,
)

/**
 * TASK-1121: the single owner of the transcript panel's sizing.
 *
 * The pixel invariant behind the block bounds: a block's worst-case
 * rendered height (max visual lines x max line height) must stay far
 * below Compose's 262,143px Constraints ceiling. TranscriptRenderSizingTest
 * computes that worst case from named inputs and pins the margin. The
 * static 4000x600 bounds breached it at the largest font scales (the
 * coordinator's AC1 probe), so the bounds moved behind
 * [sizingFor]: they divide by the square of the effective text scale
 * because the worst-case block height grows with its square (the lines
 * soft-wrap into more boxes AND every box gets taller).
 *
 * The tier axis is downward only and ships inert: [tierScale] returns
 * 1.0 for every tier today, because AC3 allows a CONSTRAINED downgrade
 * only after a measured frame-time comparison (the DeviceTier.scalingEnabled
 * precedent: the derivation ships tested, the behavior change waits for
 * its evidence). The History composable passes DeviceTier.STANDARD until
 * that measurement lands; the first downgrade wires the live tier there.
 */
internal object TranscriptRenderSizing {

    /**
     * Today's panel block bounds, what [sizingFor] returns at the default
     * effective scale (pinned exactly by the test).
     */
    const val BASELINE_BLOCK_CHARS = 4_000
    const val BASELINE_BLOCK_LINES = 600

    /**
     * Material3's default bodyMedium metrics: the panel Text's style
     * ceiling (CappedTranscriptText defaults to bodyMedium; the only
     * caller override is the smaller bodySmall). Pinned against
     * Typography() by the test, so a Material default bump fails the
     * assertion instead of silently re-opening the invariant.
     */
    const val BODY_MEDIUM_LINE_HEIGHT_SP = 20.0f
    const val BODY_MEDIUM_FONT_SIZE_SP = 14.0f

    /**
     * [tier] scales both outputs DOWNWARD only; [effectiveTextScale] is
     * the system fontScale times the app TextScale multiplier. A
     * degenerate input (a font scale of 0 cannot occur on Android) can
     * only saturate the division toward Infinity, which the clamps park
     * at the largest bound instead of throwing.
     */
    fun sizingFor(tier: DeviceTier, effectiveTextScale: Float): RenderSizing {
        val scale = tierScale(tier)
        val square = effectiveTextScale * effectiveTextScale * scale
        return RenderSizing(
            panelThresholdChars = (MAX_RENDERED_TRANSCRIPT_CHARS * scale).toInt(),
            blockChars = (BASELINE_BLOCK_CHARS / square).toInt().coerceAtMost(BASELINE_BLOCK_CHARS),
            blockLines = (BASELINE_BLOCK_LINES / square).toInt().coerceAtMost(BASELINE_BLOCK_LINES),
        )
    }

    /**
     * The tier's downward-only factor on the threshold and the block
     * bounds alike. All 1.0 today: the first measured frame-time
     * comparison is what may lower CONSTRAINED, never this table's
     * judgment.
     */
    private fun tierScale(tier: DeviceTier): Float = when (tier) {
        DeviceTier.CONSTRAINED -> 1.0f
        DeviceTier.STANDARD -> 1.0f
        DeviceTier.FAST -> 1.0f
        DeviceTier.FLAGSHIP -> 1.0f
    }
}
