package com.antivocale.app.ui.components

import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * Maintainer accessibility directive (2026-12-18, trial round 3): fix the
 * low-contrast disabled-text class once and for all, across every theme
 * family, light and dark. Material 3 renders disabled control text as
 * contentColor at 0.38 alpha, which lands below the 4.5:1 bar this app
 * holds for readable text (measured 2.2-3.0:1 across the six schemes),
 * and several controls sit disabled for whole transcription runs or
 * imports, so the state is read, not glanced at.
 *
 * [DISABLED_CONTENT_ALPHA] is the one owner of the replacement: 0.72
 * passes the 4.5:1 threshold on ALL shipped schemes over the full
 * surface-family backdrop set a disabled control can sit on (the worst
 * tone is DefaultLight's surfaceContainerHighest; 0.65 failed it at
 * 4.29:1, caught by the contract test's container sweep; thresholds
 * pinned by [com.antivocale.app.ui.theme.ContrastContractTest]) while
 * still reading as disabled against the full-alpha enabled text.
 *
 * Apply [accessibleTextButtonColors] / [accessibleOutlinedButtonColors] /
 * [accessibleButtonColors] / [accessibleIconButtonColors] at every
 * control whose disabled state is LONG-LIVED and carries a label the
 * user must read (gated on a run, an import, a capability the user
 * cannot change on this screen). A momentary disabled flash during a
 * save needs nothing: the exposure is what makes the 0.38 default a
 * defect. Sites that override more slots (the unload button's error
 * content, the dropdown's deliberately muted siblings) call
 * [disabledContentColor] directly.
 */
internal const val DISABLED_CONTENT_ALPHA = 0.72f

/** The readable disabled text color for the current scheme. */
@Composable
internal fun disabledContentColor(): Color =
    MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)

/** The M3 defaults with the readable disabled content color only. */
@Composable
internal fun accessibleTextButtonColors(): ButtonColors =
    ButtonDefaults.textButtonColors(disabledContentColor = disabledContentColor())

/** [accessibleTextButtonColors] for outlined buttons. */
@Composable
internal fun accessibleOutlinedButtonColors(): ButtonColors =
    ButtonDefaults.outlinedButtonColors(disabledContentColor = disabledContentColor())

/** [accessibleTextButtonColors] for filled buttons. */
@Composable
internal fun accessibleButtonColors(): ButtonColors =
    ButtonDefaults.buttonColors(disabledContentColor = disabledContentColor())

/** [accessibleTextButtonColors] for icon buttons. */
@Composable
internal fun accessibleIconButtonColors(): IconButtonColors =
    IconButtonDefaults.iconButtonColors(disabledContentColor = disabledContentColor())
