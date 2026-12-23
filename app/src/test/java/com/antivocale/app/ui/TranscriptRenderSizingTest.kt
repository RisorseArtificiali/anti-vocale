package com.antivocale.app.ui

import androidx.compose.material3.Typography
import kotlin.math.ceil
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
 *
 * TASK-1250 review round (2026-12-23): the short-branch guard's device
 * inputs are the CALLER'S REAL composition values (density, text width),
 * so the worst device is walked THROUGH sizingFor as inputs here
 * (density stops up to the xxxhdpi 4.0, the 156dp multi-window floor),
 * while the routing pins use a representative real phone (360dp window,
 * density 3) so the test sees what a user actually gets: the first pass
 * baked the worst case into every device and over-routed ordinary long
 * transcripts (a 9,000-char no-newline voice note went to the panel on
 * every phone; coordinator's arithmetic, confirmed).
 */
class TranscriptRenderSizingTest {

    /** The Material3 default typography's bodyMedium: the panel Text's
     *  style ceiling (CappedTranscriptText defaults to bodyMedium; the
     *  only caller override passes the smaller bodySmall). READ from the
     *  typography, never hard-coded, and cross-checked against the
     *  production constants so a Material default bump fails here. */
    private val bodyMedium = Typography().bodyMedium

    /** The worst device sizing a caller can hand the function: the
     *  largest walked density and the narrowest walked text width. */
    private fun worstSizing(effectiveScale: Float): RenderSizing =
        TranscriptRenderSizing.sizingFor(
            DeviceTier.STANDARD, effectiveScale, MAX_DENSITY, NARROWEST_TEXT_WIDTH_DP,
        )

    private fun worstCaseBlockHeightPx(
        sizing: RenderSizing,
        effectiveScale: Float,
    ): Float {
        val charWidthDp = TranscriptRenderSizing.BODY_MEDIUM_FONT_SIZE_SP *
            effectiveScale * TranscriptRenderSizing.WORST_GLYPH_EM
        val charsPerLine = (NARROWEST_TEXT_WIDTH_DP / charWidthDp).toInt().coerceAtLeast(1)
        val lineHeightPx = TranscriptRenderSizing.BODY_MEDIUM_LINE_HEIGHT_SP *
            effectiveScale * MAX_DENSITY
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
    // AC2: the default scale returns exactly today's bounds, at both the
    // modeled worst device and a representative real phone.
    // ------------------------------------------------------------------

    @Test
    fun `the default effective scale returns exactly the baseline bounds`() {
        // Worst device (density 4, 156dp text): (262,143 - 4,000) / 4 =
        // 64,535 / 80px = 806 lines (the four-node budget, see the
        // item-level test below), 156dp / 14dp = 11 chars per line.
        assertEquals(
            RenderSizing(
                TranscriptTextStore.PREVIEW_CHARS, 4_000, 600,
                shortBranchMaxVisualLines = 806, shortBranchCharsPerLine = 11,
            ),
            worstSizing(1.0f),
        )
        // A representative phone (360dp window: 296dp text, density 3):
        // 64,535 / 60px = 1075 lines, 296dp / 14dp = 21 chars per line.
        assertEquals(
            RenderSizing(
                TranscriptTextStore.PREVIEW_CHARS, 4_000, 600,
                shortBranchMaxVisualLines = 1_075, shortBranchCharsPerLine = 21,
            ),
            TranscriptRenderSizing.sizingFor(DeviceTier.STANDARD, 1.0f, 3.0f, PHONE_TEXT_WIDTH_DP),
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
                    val sizing = TranscriptRenderSizing.sizingFor(
                        tier, effectiveScale, MAX_DENSITY, NARROWEST_TEXT_WIDTH_DP,
                    )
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
                TranscriptRenderSizing.sizingFor(
                    tier, 1.0f, MAX_DENSITY, NARROWEST_TEXT_WIDTH_DP,
                ).panelThresholdChars,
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
    // a line-count bound keyed on the caller's REAL density and text
    // width; this suite walks the worst inputs THROUGH the function, so
    // the safety property holds on the worst device while routing follows
    // what the user actually sees.
    // ------------------------------------------------------------------

    @Test
    fun `the short branch's line bound keeps its single node under the margin on every device`() {
        for (step in TextScale.entries) {
            for (fontScale in SYSTEM_FONT_SCALE_STOPS) {
                for (density in DENSITY_STOPS) {
                    val effectiveScale = fontScale * step.multiplier
                    val sizing = TranscriptRenderSizing.sizingFor(
                        DeviceTier.STANDARD, effectiveScale, density, NARROWEST_TEXT_WIDTH_DP,
                    )
                    // A node the guard keeps has at most the bound's visual
                    // lines at THIS device's line height, and the four-node
                    // budget keeps that far under half the ceiling (see the
                    // item-level test for the exact ceiling split).
                    // The modelled line height ROUNDED UP to whole
                    // pixels: the text stack places lines on whole pixels,
                    // and sizingFor divides the bound by this same value.
                    val nodeHeight = sizing.shortBranchMaxVisualLines *
                        ceil(
                            TranscriptRenderSizing.BODY_MEDIUM_LINE_HEIGHT_SP *
                                effectiveScale * density,
                        )
                    assertTrue(
                        "short-branch node worst height $nodeHeight px exceeds " +
                            "${(TranscriptRenderSizing.CONSTRAINTS_CEILING_PX *
                                TranscriptRenderSizing.SAFETY_MARGIN *
                                TranscriptRenderSizing.SAFETY_MARGIN).toInt()} px " +
                            "at effective scale $effectiveScale, density $density",
                        nodeHeight <= TranscriptRenderSizing.CONSTRAINTS_CEILING_PX *
                            TranscriptRenderSizing.SAFETY_MARGIN *
                            TranscriptRenderSizing.SAFETY_MARGIN,
                    )
                }
            }
        }
    }

    @Test
    fun `a full card of guarded short-branch nodes stays under the ceiling on every device`() {
        // The crash axis is the History ITEM's total height, and one
        // expanded card can carry up to FOUR guarded short-branch nodes:
        // the result block plus the summary, the original and the
        // superseded first pass through LabeledTranscriptBlock. The
        // budget is the ceiling minus the generous chrome allowance,
        // split across those four nodes; the allowance is the margin.
        for (step in TextScale.entries) {
            for (fontScale in SYSTEM_FONT_SCALE_STOPS) {
                for (density in DENSITY_STOPS) {
                    val effectiveScale = fontScale * step.multiplier
                    val sizing = TranscriptRenderSizing.sizingFor(
                        DeviceTier.STANDARD, effectiveScale, density, NARROWEST_TEXT_WIDTH_DP,
                    )
                    // The modelled line height ROUNDED UP to whole
                    // pixels: the text stack places lines on whole pixels,
                    // and sizingFor divides the bound by this same value.
                    val nodeHeight = sizing.shortBranchMaxVisualLines *
                        ceil(
                            TranscriptRenderSizing.BODY_MEDIUM_LINE_HEIGHT_SP *
                                effectiveScale * density,
                        )
                    val itemHeight = nodeHeight * TranscriptRenderSizing.MAX_GUARDED_NODES_PER_CARD +
                        TranscriptRenderSizing.SHORT_BRANCH_ITEM_CHROME_PX
                    assertTrue(
                        "item total $itemHeight px (4 guarded nodes + chrome allowance) " +
                            "exceeds the ceiling at effective scale $effectiveScale, density $density",
                        itemHeight <= TranscriptRenderSizing.CONSTRAINTS_CEILING_PX,
                    )
                }
            }
        }
    }

    @Test
    fun `the worst short-branch texts route to the panel at every scale`() {
        for (step in TextScale.entries) {
            for (fontScale in SYSTEM_FONT_SCALE_STOPS) {
                val effectiveScale = fontScale * step.multiplier
                val sizing = worstSizing(effectiveScale)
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
    fun `ordinary transcripts stay on the short branch on a real phone`() {
        // AC4 pin (review round): on a representative phone (360dp window,
        // density 3), ordinary transcripts INCLUDING a 20,000-char
        // no-newline voice note stay on the full-height short branch at
        // the default scale. The baked-worst-case first pass panelled
        // everything above 9,009 chars on every phone; with the real
        // inputs the routing threshold moves to 22,932 chars (the boundary
        // test below pins the exact number).
        val ordinary = listOf(
            "ciao mondo\nseconda riga\n" + "parola ".repeat(50),
            "x".repeat(800),
            (1..30).joinToString("\n") { "riga inventata $it" },
            "x".repeat(20_000),
        )
        for (text in ordinary) {
            val sizing = TranscriptRenderSizing.sizingFor(
                DeviceTier.STANDARD, 1.0f, 3.0f, PHONE_TEXT_WIDTH_DP,
            )
            val estimate = TranscriptRenderSizing.estimatedVisualLines(
                text, sizing.shortBranchCharsPerLine,
            )
            assertTrue(
                "ordinary transcript (${text.length} chars) must stay on the short branch " +
                    "(estimate $estimate, bound ${sizing.shortBranchMaxVisualLines})",
                !sizing.panelled(text),
            )
        }
    }

    @Test
    fun `the no-newline routing threshold on a 360dp window at density 3`() {
        // The review round's requested numbers, pinned at the exact
        // boundary: default scale routes above 22,575 chars (1,075 lines
        // x 21 chars per line); fontScale 2.0 x XLARGE routes above 3,304
        // chars (413 lines x 8 chars per line).
        val defaultSizing = TranscriptRenderSizing.sizingFor(
            DeviceTier.STANDARD, 1.0f, 3.0f, PHONE_TEXT_WIDTH_DP,
        )
        assertEquals(1_075, defaultSizing.shortBranchMaxVisualLines)
        assertEquals(21, defaultSizing.shortBranchCharsPerLine)
        assertEquals(22_575, defaultSizing.shortBranchMaxVisualLines * defaultSizing.shortBranchCharsPerLine)
        assertTrue(!defaultSizing.panelled("x".repeat(22_575)))
        assertTrue(defaultSizing.panelled("x".repeat(22_576)))

        val maxScaleSizing = TranscriptRenderSizing.sizingFor(
            DeviceTier.STANDARD, 2.0f * TextScale.XLARGE.multiplier, 3.0f, PHONE_TEXT_WIDTH_DP,
        )
        assertEquals(413, maxScaleSizing.shortBranchMaxVisualLines)
        assertEquals(8, maxScaleSizing.shortBranchCharsPerLine)
        assertEquals(3_304, maxScaleSizing.shortBranchMaxVisualLines * maxScaleSizing.shortBranchCharsPerLine)
        assertTrue(!maxScaleSizing.panelled("x".repeat(3_304)))
        assertTrue(maxScaleSizing.panelled("x".repeat(3_305)))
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
        val sizing = worstSizing(1.0f)
        val lineHeightPx = TranscriptRenderSizing.BODY_MEDIUM_LINE_HEIGHT_SP * 1.0f * MAX_DENSITY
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

    companion object {
        /** Android's system font-scale slider stops, smallest to largest
         *  (`font_scale` 0.85 to 2.0; the accessibility slider offers
         *  these seven). Every stop is walked so a future sizing change
         *  whose height curve peaks between the ends cannot slip through. */
        private val SYSTEM_FONT_SCALE_STOPS = listOf(0.85f, 1.0f, 1.1f, 1.2f, 1.3f, 1.5f, 2.0f)

        /** Density stops walked THROUGH sizingFor as inputs: the mdpi 1.0
         *  floor, the ~xxhdpi 2.75 class the test devices report, a
         *  representative 3.0 phone, and the xxxhdpi 4.0 worst device. */
        // 2.625 is the fractional stop: 20sp x 2.625 = 52.5px, the line
        // height that renders at 53px on the whole-pixel text stack, the
        // final-round rounding case.
        private val DENSITY_STOPS = listOf(1.0f, 2.625f, 2.75f, 3.0f, 4.0f)

        /** The largest density a shipped device reports: the xxxhdpi bucket,
         *  640dpi = 4.0. A test input now, not a production constant: the
         *  guard keys on the caller's real density. */
        private const val MAX_DENSITY = 4.0f

        /** The narrowest window the app can get: AOSP's default minimum
         *  resizable task size in multi-window, 220dp (CTS
         *  DEFAULT_RESIZABLE_TASK_SIZE_DP, framework
         *  default_minimal_size_resizable_task). OEM overlays may go lower;
         *  the margin below absorbs that. */
        private const val NARROWEST_WINDOW_DP = 220f

        /** The History card's horizontal chrome between the window edge and
         *  the panel text, measured from the layout chain: 12dp card/list
         *  padding x2 + 12dp card-column padding x2 + 8dp panel inner padding
         *  x2 = 64dp (HistoryTab's log card, CappedTranscriptText's panel). */
        private const val PANEL_CHROME_DP = 64f

        /** The narrowest text width the composable can get: the 220dp
         *  multi-window floor minus the 64dp card chrome. The worst INPUT
         *  the invariant walk feeds sizingFor, matching what BoxWithConstraints
         *  would report in that window. */
        private const val NARROWEST_TEXT_WIDTH_DP = NARROWEST_WINDOW_DP - PANEL_CHROME_DP

        /** A representative real phone's text width: a 360dp window minus
         *  the same 64dp card chrome = 296dp. The routing pins feed this
         *  through sizingFor so the test sees what a user actually gets. */
        private const val PHONE_TEXT_WIDTH_DP = 360f - PANEL_CHROME_DP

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
