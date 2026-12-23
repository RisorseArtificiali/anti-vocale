package com.antivocale.app.ui

import androidx.compose.material3.Typography
import com.antivocale.app.data.local.TranscriptTextStore
import com.antivocale.app.transcription.DeviceTier
import com.antivocale.app.ui.theme.TextScale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1121: the pixel-invariant pin. A panel block's worst-case rendered
 * height must stay far below Compose's Constraints ceiling, with the
 * margin explicit and every input named. The block bounds behind the
 * assertion are the SHIPPED ones (TranscriptRenderSizing.sizingFor at the
 * walked scales), so the invariant re-opens the day someone raises them.
 *
 * AC1 probe record (2026-12-23): against the PRE-TASK static 4000x600
 * bounds the same arithmetic gives 1,452 visual lines x 208px = 301,816px
 * at the worst case (fontScale 2.0 x XLARGE, density 4, chars-per-line 4
 * on the narrowest panel), which is OVER the 262,143px ceiling: AC1
 * failed, AC2 applied, the bounds moved behind sizingFor.
 */
class TranscriptRenderSizingTest {

    /** The Material3 default typography's bodyMedium: the panel Text's
     *  style ceiling (CappedTranscriptText defaults to bodyMedium; the
     *  only caller override passes the smaller bodySmall). READ from the
     *  typography, never hard-coded, and cross-checked against the
     *  production constants so a Material default bump fails here. */
    private val bodyMedium = Typography().bodyMedium

    private fun worstCaseBlockHeightPx(
        sizing: RenderSizing,
        effectiveScale: Float,
    ): Float {
        val textWidthDp = NARROWEST_WINDOW_DP - PANEL_CHROME_DP
        val charWidthDp = TranscriptRenderSizing.BODY_MEDIUM_FONT_SIZE_SP *
            effectiveScale * TranscriptRenderSizing.WORST_GLYPH_EM
        val charsPerLine = (textWidthDp / charWidthDp).toInt().coerceAtLeast(1)
        val lineHeightPx = TranscriptRenderSizing.BODY_MEDIUM_LINE_HEIGHT_SP *
            effectiveScale * TranscriptRenderSizing.MAX_DENSITY
        val visualLines = worstCaseVisualLines(sizing.blockChars, sizing.blockLines, charsPerLine)
        return visualLines * lineHeightPx
    }

    private fun assertHolds(sizing: RenderSizing, effectiveScale: Float) {
        val height = worstCaseBlockHeightPx(sizing, effectiveScale)
        val ceiling = TranscriptRenderSizing.CONSTRAINTS_CEILING_PX
        val margin = TranscriptRenderSizing.SAFETY_MARGIN
        assertTrue(
            "worst-case block height $height px exceeds " +
                "${(ceiling * margin).toInt()} px " +
                "(the $margin margin under the $ceiling ceiling) " +
                "for sizing $sizing at effective scale $effectiveScale",
            height <= ceiling * margin,
        )
    }

    // ------------------------------------------------------------------
    // AC1 support: the production constants track the real typography.
    // ------------------------------------------------------------------

    @Test
    fun `the production bodyMedium constants match the Material typography`() {
        assertEquals(TranscriptRenderSizing.BODY_MEDIUM_LINE_HEIGHT_SP, bodyMedium.lineHeight.value)
        assertEquals(TranscriptRenderSizing.BODY_MEDIUM_FONT_SIZE_SP, bodyMedium.fontSize.value)
    }

    // ------------------------------------------------------------------
    // AC2: the default scale returns exactly today's bounds.
    // ------------------------------------------------------------------

    @Test
    fun `the default effective scale returns exactly the baseline bounds`() {
        // TASK-1250: the two new fields' baseline values at scale 1.0:
        // 65,536 / 80px = 819 lines (a quarter of the ceiling, see the
        // item-level test below), 156dp / 14dp = 11 chars per line.
        assertEquals(
            RenderSizing(
                TranscriptTextStore.PREVIEW_CHARS, 4_000, 600,
                shortBranchMaxVisualLines = 819, shortBranchCharsPerLine = 11,
            ),
            TranscriptRenderSizing.sizingFor(DeviceTier.STANDARD, 1.0f),
        )
    }

    // ------------------------------------------------------------------
    // AC3 + AC1: every tier times every TextScale, downward only, and the
    // pixel invariant holds for each combination (at the smallest, the
    // default and the largest system font scale).
    // ------------------------------------------------------------------

    @Test
    fun `no tier or text scale ever exceeds the baseline and the invariant holds`() {
        for (tier in DeviceTier.entries) {
            for (step in TextScale.entries) {
                for (fontScale in SYSTEM_FONT_SCALE_STOPS) {
                    val effectiveScale = fontScale * step.multiplier
                    val sizing = TranscriptRenderSizing.sizingFor(tier, effectiveScale)
                    assertTrue("threshold above the storage bound: $sizing",
                        sizing.panelThresholdChars <= TranscriptTextStore.PREVIEW_CHARS)
                    assertTrue("block chars above the baseline: $sizing",
                        sizing.blockChars <= TranscriptRenderSizing.BASELINE_BLOCK_CHARS)
                    assertTrue("block lines above the baseline: $sizing",
                        sizing.blockLines <= TranscriptRenderSizing.BASELINE_BLOCK_LINES)
                    assertHolds(sizing, effectiveScale)
                }
            }
        }
    }

    @Test
    fun `every tier returns the baseline threshold today`() {
        for (tier in DeviceTier.entries) {
            assertEquals(
                TranscriptTextStore.PREVIEW_CHARS,
                TranscriptRenderSizing.sizingFor(tier, 1.0f).panelThresholdChars,
            )
        }
    }

    // ------------------------------------------------------------------
    // TASK-1250: the SHORT branch (text at or below the panel threshold,
    // one CappedTranscriptText arm without the scroll panel) carries its
    // own invariant. The crash class is not only per-node: the History
    // item's TOTAL height re-enters measure with fixed constraints
    // (emulator-proven 2026-12-23 on emulator-5600, fontScale 2.0 x
    // XLARGE, density 2.75: 480,961px as one node, and still 486,481px
    // with per-node block splitting, both past the ceiling). The guard is
    // a line-count bound: a text whose estimate passes
    // shortBranchMaxVisualLines routes to the panelled branch, so the
    // single node the short branch can still receive never reaches the
    // ceiling, with the same named half-ceiling margin as the blocks.
    // ------------------------------------------------------------------

    @Test
    fun `the short branch's line bound keeps its single node under the margin at every scale`() {
        for (step in TextScale.entries) {
            for (fontScale in SYSTEM_FONT_SCALE_STOPS) {
                val effectiveScale = fontScale * step.multiplier
                val sizing = TranscriptRenderSizing.sizingFor(DeviceTier.STANDARD, effectiveScale)
                // A node the guard keeps has at most the bound's visual
                // lines at the worst density's line height, and the bound
                // budgets a QUARTER of the ceiling per node (see the
                // item-level test).
                val nodeHeight = sizing.shortBranchMaxVisualLines *
                    TranscriptRenderSizing.BODY_MEDIUM_LINE_HEIGHT_SP *
                    effectiveScale * TranscriptRenderSizing.MAX_DENSITY
                assertTrue(
                    "short-branch node worst height $nodeHeight px exceeds " +
                        "${(TranscriptRenderSizing.CONSTRAINTS_CEILING_PX *
                            TranscriptRenderSizing.SAFETY_MARGIN *
                            TranscriptRenderSizing.SAFETY_MARGIN).toInt()} px " +
                        "at effective scale $effectiveScale",
                    nodeHeight <= TranscriptRenderSizing.CONSTRAINTS_CEILING_PX *
                        TranscriptRenderSizing.SAFETY_MARGIN * TranscriptRenderSizing.SAFETY_MARGIN,
                )
            }
        }
    }

    @Test
    fun `a full card of guarded short-branch nodes stays under the ceiling`() {
        // The crash axis is the History ITEM's total height, and one
        // expanded card can carry up to THREE guarded short-branch nodes:
        // the result block plus the summary and the original through
        // LabeledTranscriptBlock. Three quarter-ceiling nodes plus the
        // card's chrome must still leave ceiling headroom, so the bound
        // budgets a quarter of the ceiling per node.
        for (step in TextScale.entries) {
            for (fontScale in SYSTEM_FONT_SCALE_STOPS) {
                val effectiveScale = fontScale * step.multiplier
                val sizing = TranscriptRenderSizing.sizingFor(DeviceTier.STANDARD, effectiveScale)
                val nodeHeight = sizing.shortBranchMaxVisualLines *
                    TranscriptRenderSizing.BODY_MEDIUM_LINE_HEIGHT_SP *
                    effectiveScale * TranscriptRenderSizing.MAX_DENSITY
                val itemHeight = nodeHeight * MAX_GUARDED_NODES_PER_CARD + ITEM_CHROME_ALLOWANCE_PX
                assertTrue(
                    "item total $itemHeight px (3 guarded nodes + chrome) " +
                        "exceeds the ceiling at effective scale $effectiveScale",
                    itemHeight <= TranscriptRenderSizing.CONSTRAINTS_CEILING_PX,
                )
            }
        }
    }

    @Test
    fun `the worst short-branch texts route to the panel at every scale`() {
        for (step in TextScale.entries) {
            for (fontScale in SYSTEM_FONT_SCALE_STOPS) {
                val effectiveScale = fontScale * step.multiplier
                val sizing = TranscriptRenderSizing.sizingFor(DeviceTier.STANDARD, effectiveScale)
                // The largest text the short branch can receive, fully
                // newline-dense: one visual line per character. The
                // estimate counts it all and the guard routes it out.
                // DeviceTier.STANDARD only: the tier axis ships inert
                // (every tierScale is 1.0), so the other tiers return the
                // same sizing.
                val text = "\n".repeat(sizing.panelThresholdChars)
                val estimate = TranscriptRenderSizing.estimatedVisualLines(
                    text, sizing.shortBranchCharsPerLine,
                )
                assertTrue(
                    "the newline-dense threshold-sized text must route to the panel " +
                        "(estimate $estimate, bound ${sizing.shortBranchMaxVisualLines})",
                    sizing.panelled(text),
                )
            }
        }
    }

    @Test
    fun `ordinary transcripts stay on the short branch at every scale`() {
        // AC4 pin: a transcript whose estimate is under the line bound
        // renders exactly as today (the full-height single node). The
        // shapes are representative ordinary transcripts: short
        // multi-paragraph text, and a no-newline paragraph under the
        // estimate's worst chars-per-line (the estimate upper-bounds its
        // soft wraps, so the guard cannot over-route it).
        val ordinary = listOf(
            "ciao mondo\nseconda riga\n" + "parola ".repeat(50),
            "x".repeat(800),
            (1..30).joinToString("\n") { "riga inventata $it" },
        )
        for (step in TextScale.entries) {
            for (fontScale in SYSTEM_FONT_SCALE_STOPS) {
                val effectiveScale = fontScale * step.multiplier
                val sizing = TranscriptRenderSizing.sizingFor(DeviceTier.STANDARD, effectiveScale)
                for (text in ordinary) {
                    val estimate = TranscriptRenderSizing.estimatedVisualLines(
                        text, sizing.shortBranchCharsPerLine,
                    )
                    assertTrue(
                        "ordinary transcript must stay on the short branch " +
                            "(estimate $estimate, bound ${sizing.shortBranchMaxVisualLines}) " +
                            "at effective scale $effectiveScale",
                        !sizing.panelled(text),
                    )
                }
            }
        }
    }

    @Test
    fun `the estimate is an upper bound of the real visual line count`() {
        // The guard is only as safe as the estimate's upper-bound
        // property: newline handling (empty paragraphs still render a
        // line box, a trailing newline still closes its paragraph) must
        // match what a Text renders, and soft wraps can only ADD lines.
        val charsPerLine = 5
        assertEquals(3, TranscriptRenderSizing.estimatedVisualLines("a\n\nb", charsPerLine))
        assertEquals(2, TranscriptRenderSizing.estimatedVisualLines("ab\n", charsPerLine))
        assertEquals(4001, TranscriptRenderSizing.estimatedVisualLines("\n".repeat(4000), charsPerLine))
        assertEquals(3, TranscriptRenderSizing.estimatedVisualLines("abcdefghij\nx", charsPerLine))
        assertEquals(1, TranscriptRenderSizing.estimatedVisualLines("", charsPerLine))
    }

    @Test
    fun `the pre-fix unbounded short branch demonstrably breached the ceiling`() {
        // Kept as arithmetic documentation, cross-checked on the emulator:
        // the worst short-branch text as ONE node (the pre-fix rendering)
        // exceeds the ceiling even at the default scale and the modeled
        // worst density, and the emulator measured 480,961px at its own
        // 2.75 density past the larger scales. The fix is load-bearing.
        val sizing = TranscriptRenderSizing.sizingFor(DeviceTier.STANDARD, 1.0f)
        val lineHeightPx = TranscriptRenderSizing.BODY_MEDIUM_LINE_HEIGHT_SP * 1.0f *
            TranscriptRenderSizing.MAX_DENSITY
        val worstLines = sizing.panelThresholdChars + 1
        assertTrue(
            "pre-fix worst single node (${worstLines * lineHeightPx} px) should exceed the ceiling",
            worstLines * lineHeightPx > TranscriptRenderSizing.CONSTRAINTS_CEILING_PX,
        )
    }

    // ------------------------------------------------------------------
    // AC4: the storage write bound does not move.
    // ------------------------------------------------------------------

    @Test
    fun `the storage write bound stays 30000`() {
        assertEquals(30_000, TranscriptTextStore.PREVIEW_CHARS)
    }

    @Test
    fun `the test chrome model matches the production narrowest width`() {
        // TASK-1250 code-review pin: the local window/chrome pair and the
        // production NARROWEST_TEXT_WIDTH_DP must stay the same number, or
        // a one-sided edit silently weakens the guard's model.
        assertEquals(
            TranscriptRenderSizing.NARROWEST_TEXT_WIDTH_DP,
            NARROWEST_WINDOW_DP - PANEL_CHROME_DP,
        )
    }

    companion object {
        /** Android's system font-scale slider stops, smallest to largest
         *  (`font_scale` 0.85 to 2.0; the accessibility slider offers
         *  these seven). Every stop is walked so a future sizing change
         *  whose height curve peaks between the ends cannot slip through. */
        private val SYSTEM_FONT_SCALE_STOPS = listOf(0.85f, 1.0f, 1.1f, 1.2f, 1.3f, 1.5f, 2.0f)

        // The ceiling, margin, worst density and worst glyph are the
        // production constants (TranscriptRenderSizing): one declaration
        // per number, so a production change moves this test with it. Only
        // the window/chrome pair stays local: its 64dp chrome breakdown is
        // the derivation record the production
        // NARROWEST_TEXT_WIDTH_DP (220f - 64f) does not carry.

        /** The most guarded short-branch CappedTranscriptText nodes one
         *  expanded History card can render: the result block, plus the
         *  summary and the original through LabeledTranscriptBlock. */
        private const val MAX_GUARDED_NODES_PER_CARD = 3

        /** Chrome allowance (px) for the rest of the card around those
         *  nodes: labels, spacers, paddings, dividers and the progress
         *  line at the worst density. Generous; the item test below
         *  spends it against the ceiling. */
        private const val ITEM_CHROME_ALLOWANCE_PX = 1_000

        /** The narrowest window the app can get: AOSP's default minimum
         *  resizable task size in multi-window, 220dp (CTS
         *  DEFAULT_RESIZABLE_TASK_SIZE_DP, framework
         *  default_minimal_size_resizable_task). OEM overlays may go lower;
         *  the margin below absorbs that. */
        private const val NARROWEST_WINDOW_DP = 220f

        /** The History card's horizontal chrome between the window edge and
         *  the panel text, measured from the layout chain: 12dp card/list
         *  padding x2 + 12dp card-column padding x2 + 8dp panel inner padding
         *  x2 = 64dp (HistoryTab's log card, CappedTranscriptText's panel).
         *  A val on purpose, not a const: keeping it non-constant stops the
         *  compiler folding the chrome pin below into an always-true check. */
        @Suppress("MayBeConstant")
        private val PANEL_CHROME_DP = 64f

        /**
         * The worst adversarial block, the TASK-506 newline-dense repetition
         * shape: as many newlines as the block-line bound allows (each renders
         * a line box for the price of one char), every remaining char
         * concentrated in ONE logical line that soft-wraps into
         * chars/charsPerLine further boxes, and 2 lines of allowance for the
         * first/last line's natural-metric overflow once lineHeight applies.
         */
        private fun worstCaseVisualLines(blockChars: Int, blockLines: Int, charsPerLine: Int): Int {
            val newlineCount = minOf(blockLines - 1, blockChars)
            val remainingChars = (blockChars - newlineCount).coerceAtLeast(0)
            return newlineCount + 1 + remainingChars / charsPerLine + 2
        }
    }
}
