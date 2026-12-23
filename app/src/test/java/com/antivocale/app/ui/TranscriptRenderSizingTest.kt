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
            effectiveScale * WORST_GLYPH_EM
        val charsPerLine = (textWidthDp / charWidthDp).toInt().coerceAtLeast(1)
        val lineHeightPx = TranscriptRenderSizing.BODY_MEDIUM_LINE_HEIGHT_SP *
            effectiveScale * MAX_DENSITY
        val visualLines = worstCaseVisualLines(sizing.blockChars, sizing.blockLines, charsPerLine)
        return visualLines * lineHeightPx
    }

    private fun assertHolds(sizing: RenderSizing, effectiveScale: Float) {
        val height = worstCaseBlockHeightPx(sizing, effectiveScale)
        assertTrue(
            "worst-case block height $height px exceeds " +
                "${(CONSTRAINTS_CEILING_PX * SAFETY_MARGIN).toInt()} px " +
                "(the $SAFETY_MARGIN margin under the $CONSTRAINTS_CEILING_PX ceiling) " +
                "for sizing $sizing at effective scale $effectiveScale",
            height <= CONSTRAINTS_CEILING_PX * SAFETY_MARGIN,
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
        assertEquals(
            RenderSizing(TranscriptTextStore.PREVIEW_CHARS, 4_000, 600),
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
    // AC4: the storage write bound does not move.
    // ------------------------------------------------------------------

    @Test
    fun `the storage write bound stays 30000`() {
        assertEquals(30_000, TranscriptTextStore.PREVIEW_CHARS)
    }

    companion object {
        /** Compose's Constraints cap: the 18-bit max a measured node height
         *  cannot exceed (the TASK-506 crash class breached at 262142px;
         *  issuetracker b/312294386). */
        private const val CONSTRAINTS_CEILING_PX = 262_143

        /** The explicit named safety margin: the worst-case block height must
         *  stay at or below HALF the ceiling, not merely below it. */
        private const val SAFETY_MARGIN = 0.5f

        /** Android's system font-scale slider stops, smallest to largest
         *  (`font_scale` 0.85 to 2.0; the accessibility slider offers
         *  these seven). Every stop is walked so a future sizing change
         *  whose height curve peaks between the ends cannot slip through. */
        private val SYSTEM_FONT_SCALE_STOPS = listOf(0.85f, 1.0f, 1.1f, 1.2f, 1.3f, 1.5f, 2.0f)

        /** The largest density a shipped device reports: the xxxhdpi bucket,
         *  640dpi = 4.0. */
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

        /** The worst-case glyph: a full-width ideograph advances 1em, the
         *  width real CJK transcript text carries (the same 1em assumption
         *  TranscriptTextStore's byte math uses for CJK). */
        private const val WORST_GLYPH_EM = 1.0f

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
