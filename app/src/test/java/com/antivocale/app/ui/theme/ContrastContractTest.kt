package com.antivocale.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Maintainer accessibility directive (2026-12-18): the disabled-text
 * contrast contract, computed over EVERY shipped scheme (three families,
 * light and dark) so a new theme or a palette edit that breaks the bar
 * fails here, not in a maintainer trial. The contract backs
 * [com.antivocale.app.ui.components.DISABLED_CONTENT_ALPHA]: the app
 * renders disabled labels for whole transcription runs, so they are read,
 * and 4.5:1 is the bar the app already holds for readable text.
 */
class ContrastContractTest {

    private val schemes = ALL_SHIPPED_COLOR_SCHEMES

    private fun ratio(fg: Color, bg: Color): Double {
        val lf = fg.luminance() + 0.05
        val lb = bg.luminance() + 0.05
        return (maxOf(lf.toDouble(), lb.toDouble()) / minOf(lf.toDouble(), lb.toDouble()))
    }

    private fun blended(fg: Color, bg: Color, alpha: Float): Color =
        Color(
            red = fg.red * alpha + bg.red * (1 - alpha),
            green = fg.green * alpha + bg.green * (1 - alpha),
            blue = fg.blue * alpha + bg.blue * (1 - alpha),
        )

    @Test
    fun `onSurface itself passes on every scheme`() {
        schemes.forEach { (name, scheme) ->
            val r = ratio(scheme.onSurface, scheme.surface)
            assertTrue("$name onSurface ${"%.2f".format(r)}:1 < 7:1", r >= 7.0)
        }
    }

    @Test
    fun `the library default disabled alpha FAILS the bar, documented`() {
        // The defect being fixed, pinned as a fact: M3's 0.38 lands below
        // 4.5:1 on at least one scheme (worst: light on light). If this
        // ever passes, the palettes changed and the override may be
        // retire-able - revisit, do not just delete the assert.
        val failing = schemes.any { (_, scheme) ->
            ratio(blended(scheme.onSurface, scheme.surface, 0.38f), scheme.surface) < 4.5
        }
        assertTrue("every scheme now survives 0.38, which means the override is retire-able; revisit it then", failing)
    }

    @Test
    fun `DISABLED_CONTENT_ALPHA passes 4_5 to 1 on every scheme`() {
        // The disabled text must hold the bar on every backdrop a
        // disabled control actually sits on, not just surface (cards and
        // dialogs ride the container tones).
        schemes.forEach { (name, scheme) ->
            val backdrops = listOf(
                "surface" to scheme.surface,
                "background" to scheme.background,
                "surfaceVariant" to scheme.surfaceVariant,
                "surfaceDim" to scheme.surfaceDim,
                "surfaceBright" to scheme.surfaceBright,
                "surfaceContainerLowest" to scheme.surfaceContainerLowest,
                "surfaceContainerLow" to scheme.surfaceContainerLow,
                "surfaceContainer" to scheme.surfaceContainer,
                "surfaceContainerHigh" to scheme.surfaceContainerHigh,
                "surfaceContainerHighest" to scheme.surfaceContainerHighest,
            )
            backdrops.forEach { (tone, backdrop) ->
                val disabled = blended(
                    scheme.onSurface, backdrop,
                    com.antivocale.app.ui.components.DISABLED_CONTENT_ALPHA,
                )
                val r = ratio(disabled, backdrop)
                assertTrue(
                    "$name/$tone disabled ${"%.2f".format(r)}:1 < 4.5:1",
                    r >= 4.5,
                )
            }
        }
    }

    @Test
    fun `error content passes on every scheme`() {
        // The unload button's enabled label and its caption ride error;
        // keep the destructive color readable on every surface.
        schemes.forEach { (name, scheme) ->
            val r = ratio(scheme.error, scheme.surface)
            assertTrue("$name error ${"%.2f".format(r)}:1 < 4.5:1", r >= 4.5)
        }
    }

    @Test
    fun `errorContainer content passes on every scheme`() {
        // TASK-1186: the pinned errorContainer/onErrorContainer pair backs
        // the interrupted banner, the wiped-imports banner, the OAuth error
        // card and the no-fit FitChip; the content is body/label text, so
        // the bar is the app's readable-text 4.5:1 on every shipped scheme.
        schemes.forEach { (name, scheme) ->
            val r = ratio(scheme.onErrorContainer, scheme.errorContainer)
            assertTrue("$name onErrorContainer ${"%.2f".format(r)}:1 < 4.5:1", r >= 4.5)
        }
    }
}
