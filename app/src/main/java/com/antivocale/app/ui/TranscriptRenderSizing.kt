package com.antivocale.app.ui

import com.antivocale.app.transcription.DeviceTier
import kotlin.math.ceil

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
 * node, 486,481px as bounded blocks, both fatal). The budget is the
 * ceiling minus a generous item-chrome allowance, split across the FOUR
 * guarded nodes one expanded History card can carry (the result block
 * plus the summary, the original and the superseded first pass through
 * LabeledTranscriptBlock): the allowance IS the item's margin, sized at
 * several times the card's real chrome at the worst density.
 *
 * The guard's two device inputs are the CALLER'S REAL composition values
 * (the LocalDensity density and the text width the node actually gets),
 * not global worst cases: the review round's finding was that baked
 * worst-case constants over-route ordinary long transcripts (a 9,000-char
 * no-newline transcript went to the panel on every phone). The invariant
 * test walks the worst inputs (density up to 4, the 156dp multi-window
 * floor) THROUGH the function instead, so the safety property holds on
 * the worst device while routing follows what the user actually sees.
 *
 * [shortBranchCharsPerLine] is the estimate's chars-per-line input at
 * that real text width, assuming the 1em worst glyph.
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
     * TASK-1250's pinned numbers, shared with the invariant test: Compose's
     * Constraints ceiling (18-bit max a measured node height can carry;
     * issuetracker b/312294386) and the margin the bounds budget under it.
     * The density and the narrowest text width are NOT constants here: the
     * guard's inputs are the caller's real composition values, and the
     * worst device (density 4, the 156dp multi-window floor) is walked
     * through the function by the test, not baked into every device.
     */
    const val CONSTRAINTS_CEILING_PX = 262_143
    const val SAFETY_MARGIN = 0.5f

    /**
     * The most guarded short-branch CappedTranscriptText nodes one
     * expanded History card can render: the result block, plus the
     * summary, the original and the superseded first pass through
     * LabeledTranscriptBlock (HistoryTab's expanded view: all four can
     * coexist on a refined two-pass run with a summary).
     */
    const val MAX_GUARDED_NODES_PER_CARD = 4

    /**
     * The expanded card's chrome allowance (px): the budget's margin. The
     * four guarded nodes split the ceiling MINUS this, so the number is
     * deliberately generous: several times the labels, spacers, paddings
     * and dividers the card actually stacks at the worst density.
     */
    const val SHORT_BRANCH_ITEM_CHROME_PX = 4_000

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
     * the system fontScale times the app TextScale multiplier. The
     * short-branch guard's two device inputs are the caller's REAL
     * composition values: [density] (LocalDensity.current.density) and
     * [textWidthDp] (the width the node's text actually gets, measured
     * by the caller). Degenerate inputs fail SAFE: a nonpositive or
     * non-finite width (an unmeasured moment, or a host handing the node
     * Constraints.Infinity) parks the chars-per-line estimate at 1, the
     * maximal line estimate, so the guard routes everything to the
     * panel; a density of 0 parks the bound's division on its floor. A
     * font scale of 0 cannot occur on Android and is not modeled.
     */
    fun sizingFor(
        tier: DeviceTier,
        effectiveTextScale: Float,
        density: Float,
        textWidthDp: Float,
    ): RenderSizing {
        val scale = tierScale(tier)
        val square = effectiveTextScale * effectiveTextScale * scale
        // The text stack places lines on whole pixels, so a fractional
        // modelled line height (20sp x 2.625 = 52.5px) renders up to 1px
        // taller per line: the bound divides by the ROUNDED-UP height or
        // a full card's rounding alone would eat most of the chrome
        // allowance (final round finding: 4 x 1,229 lines x 0.5px =
        // 2,458px of the 4,000px budget at density 2.625).
        val lineHeightPx = ceil(
            BODY_MEDIUM_LINE_HEIGHT_SP * effectiveTextScale * density.coerceAtLeast(1f),
        )
        val charWidthDp = BODY_MEDIUM_FONT_SIZE_SP * effectiveTextScale * WORST_GLYPH_EM
        // Infinity.toInt() is Int.MAX_VALUE (the guard's off state), so a
        // non-finite width must become 0 here, not flow through: the
        // safest estimate is one char per line.
        val safeTextWidthDp = if (textWidthDp.isFinite()) textWidthDp else 0f
        return RenderSizing(
            panelThresholdChars = (MAX_RENDERED_TRANSCRIPT_CHARS * scale).toInt(),
            blockChars = (BASELINE_BLOCK_CHARS / square).toInt().coerceAtMost(BASELINE_BLOCK_CHARS),
            blockLines = (BASELINE_BLOCK_LINES / square).toInt().coerceAtMost(BASELINE_BLOCK_LINES),
            shortBranchMaxVisualLines =
                ((CONSTRAINTS_CEILING_PX - SHORT_BRANCH_ITEM_CHROME_PX) /
                    MAX_GUARDED_NODES_PER_CARD / lineHeightPx)
                    .toInt().coerceAtLeast(1),
            shortBranchCharsPerLine = (safeTextWidthDp / charWidthDp).toInt().coerceAtLeast(1),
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
