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
 *
 * TASK-1250: [shortBranchMaxVisualLines] bounds the SHORT branch (text at
 * or below the threshold, rendered as ONE unbounded node): a text whose
 * [TranscriptRenderSizing.estimatedVisualLines] estimate passes it routes
 * to the panelled branch, because the crash class is not only per-node.
 * The History item's TOTAL measured height re-enters measure with fixed
 * constraints, so an item over the ceiling throws regardless of how the
 * text is internally split (emulator-proven 2026-12-23: 480,961px as one
 * node, 486,481px as bounded blocks, both fatal). The bound budgets a
 * QUARTER of the ceiling per node: one History card can carry up to three
 * guarded short-branch nodes (the result block plus the summary and the
 * original through LabeledTranscriptBlock), three quarter-ceiling nodes
 * plus the card chrome still leave a quarter of the ceiling free, and a
 * kept node then never reaches the ceiling whatever the device's density.
 *
 * [shortBranchCharsPerLine] is the estimate's chars-per-line input at the
 * worst window (the 220dp multi-window floor minus the card chrome), the
 * same worst case the invariant test models. It is the WORST caller's
 * width, measured: the History log card and the Ask answer dialog both
 * leave 156dp of text in that window; the reading sheet is wider (56dp
 * chrome, 164dp), so the estimate upper-bounds every caller's wraps.
 */
internal data class RenderSizing(
    val panelThresholdChars: Int,
    val blockChars: Int,
    val blockLines: Int,
    val shortBranchMaxVisualLines: Int,
    val shortBranchCharsPerLine: Int,
) {
    /**
     * The render-route decision: the char threshold OR the TASK-1250 line
     * guard. False keeps a transcript on the short branch, exactly the
     * historical full-height single-node rendering. The char arm returns
     * before the O(n) line estimate runs: a panelled-length text needs no
     * estimate.
     */
    fun panelled(text: String): Boolean {
        if (text.length > panelThresholdChars) return true
        return TranscriptRenderSizing.estimatedVisualLines(text, shortBranchCharsPerLine) >
            shortBranchMaxVisualLines
    }
}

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
     * TASK-1250 worst-case inputs of the SHORT-branch guard, shared with
     * the invariant test so the two never diverge: Compose's Constraints
     * ceiling (18-bit max a measured node height can carry; issuetracker
     * b/312294386), the pinned half-ceiling margin, the xxxhdpi worst
     * density, and the narrowest text width the composable can get (AOSP's
     * 220dp multi-window task floor minus the History card chrome).
     */
    const val CONSTRAINTS_CEILING_PX = 262_143
    const val SAFETY_MARGIN = 0.5f
    const val MAX_DENSITY = 4.0f
    // 220dp window minus 64dp card chrome; the chrome's breakdown is
    // recorded in TranscriptRenderSizingTest's companion.
    const val NARROWEST_TEXT_WIDTH_DP = 220f - 64f

    /** The worst-case glyph: a full-width ideograph advances 1em, the
     *  width real CJK transcript text carries (the same 1em assumption
     *  TranscriptTextStore's byte math uses for CJK). DOCUMENTED RESIDUAL,
     *  shared with the shipped TASK-1121 block model: rare single glyphs
     *  advance wider than 1em (the U+FDFD ligature reaches 2-3em), so a
     *  transcript built from them can wrap denser than the estimate and
     *  undercut the guard's upper bound. Closing that needs a wider-glyph
     *  model in BOTH this guard and the panel block bounds, not here
     *  alone. */
    const val WORST_GLYPH_EM = 1.0f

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
        val maxLineHeightPx = BODY_MEDIUM_LINE_HEIGHT_SP * effectiveTextScale * MAX_DENSITY
        val charWidthDp = BODY_MEDIUM_FONT_SIZE_SP * effectiveTextScale * WORST_GLYPH_EM
        return RenderSizing(
            panelThresholdChars = (MAX_RENDERED_TRANSCRIPT_CHARS * scale).toInt(),
            blockChars = (BASELINE_BLOCK_CHARS / square).toInt().coerceAtMost(BASELINE_BLOCK_CHARS),
            blockLines = (BASELINE_BLOCK_LINES / square).toInt().coerceAtMost(BASELINE_BLOCK_LINES),
            shortBranchMaxVisualLines =
                ((CONSTRAINTS_CEILING_PX * SAFETY_MARGIN * SAFETY_MARGIN) / maxLineHeightPx)
                    .toInt().coerceAtLeast(1),
            shortBranchCharsPerLine = (NARROWEST_TEXT_WIDTH_DP / charWidthDp).toInt().coerceAtLeast(1),
        )
    }

    /**
     * TASK-1250: an UPPER bound of the text's visual lines (logical lines
     * plus soft wraps) at [charsPerLine] characters per rendered line,
     * assuming the worst glyph advances 1em ([WORST_GLYPH_EM], the same
     * worst case the invariant test models for full-width script). Each
     * paragraph (newline-separated, empty paragraphs included: an empty
     * paragraph still renders its line box) contributes at least one line
     * and one line per full charsPerLine run. Real rendering can only
     * wrap at least as wide, so real lines never exceed the estimate.
     */
    fun estimatedVisualLines(text: String, charsPerLine: Int): Int {
        if (text.isEmpty()) return 1
        var lines = 0
        var paragraphChars = 0
        for (c in text) {
            if (c == '\n') {
                lines += visualLinesFor(paragraphChars, charsPerLine)
                paragraphChars = 0
            } else {
                paragraphChars++
            }
        }
        return lines + visualLinesFor(paragraphChars, charsPerLine)
    }

    /** A paragraph's rendered lines: an empty paragraph still renders its
     *  line box, so at least one; otherwise the chars ceiling-divided. */
    private fun visualLinesFor(paragraphChars: Int, charsPerLine: Int): Int =
        if (paragraphChars == 0) 1 else (paragraphChars + charsPerLine - 1) / charsPerLine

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
