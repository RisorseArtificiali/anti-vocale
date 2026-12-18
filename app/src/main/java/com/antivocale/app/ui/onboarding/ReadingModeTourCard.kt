package com.antivocale.app.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.antivocale.app.R
import com.antivocale.app.ui.ReadingMode

/**
 * TASK-1210 (maintainer green light 2026-12-18): the tour's final step
 * teaches the three reading modes with a DRAWN miniature of each (no
 * screenshot assets: nothing personal, nothing locale-baked, and the
 * colors follow the live scheme) and lets the user pick theirs before
 * Done. The preselected value mirrors the live preference (NOTIFICATION
 * is the shipped default); Skip leaves the preference untouched, Done
 * saves the picked mode through the tour-quiet variant of the setter
 * ([com.antivocale.app.ui.viewmodel.SettingsViewModel.saveReadingModeFromTour];
 * same write, no Settings uiState theater). The bubble option is offered only
 * above the bubble API floor and carries the ColorOS caveat the Settings
 * description carries, because the tour is exactly where a bubble-ready
 * user meets that surprise for the first time.
 */
@Composable
fun ReadingModeTourCard(
    preselected: ReadingMode,
    modifier: Modifier = Modifier,
    onDone: (ReadingMode) -> Unit,
    onSkip: () -> Unit,
) {
    // Keyed on preselected (review round on TASK-1212): the flow's first
    // frame carries the default seed and the stored value arrives from the
    // async DataStore collector; without the key, Done could save the
    // stale default over a stored choice. A pick made before the emission
    // lands would be re-seeded, but the emission is milliseconds after
    // composition while the card asks the user to look at miniatures first.
    var picked by remember(preselected) { mutableStateOf(preselected) }
    TourCardScaffold(
        step = TourStep.ReadingMode,
        primaryLabelRes = R.string.tour_done,
        modifier = modifier,
        onPrimary = { onDone(picked) },
        onSkip = onSkip,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // Radio semantics for TalkBack: one group, per-option state.
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ReadingMode.offeredAt().forEach { mode ->
                ModeOption(
                    mode = mode,
                    selected = picked == mode,
                    modifier = Modifier.weight(1f),
                    onClick = { picked = mode },
                )
            }
        }
        // picked can only be BUBBLE through an offered option: a stored
        // BUBBLE preselect degrades to SHEET below the gate (fromName).
        if (picked == ReadingMode.BUBBLE) {
            Text(
                text = stringResource(R.string.tour_bubble_caveat),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** One tappable option: the drawn miniature plus the existing option label. */
@Composable
private fun ModeOption(
    mode: ReadingMode,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val borderColor = if (selected) MaterialTheme.colorScheme.primary
    else MaterialTheme.colorScheme.outlineVariant
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .border(BorderStroke(2.dp, borderColor), RoundedCornerShape(12.dp))
            // Radio semantics (review round on TASK-1210): the selection
            // must reach accessibility services, not live only in the
            // border color.
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ModeMiniature(mode)
        Text(
            text = stringResource(mode.nameRes),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** Clip-then-paint in one step: every miniature block is a colored slab. */
private fun Modifier.slab(shape: Shape, color: Color): Modifier =
    clip(shape).background(color)

/**
 * The drawn miniature (roughly a 3:5 phone frame): every mode draws the
 * same frame so the DIFFERENCE is what the mode changes, which is the
 * whole lesson.
 */
@Composable
private fun ModeMiniature(mode: ReadingMode) {
    val frame = MaterialTheme.colorScheme.surfaceContainer
    val chat = MaterialTheme.colorScheme.surfaceContainerHighest
    val panel = MaterialTheme.colorScheme.surface
    val accent = MaterialTheme.colorScheme.primary
    Box(
        modifier = Modifier
            .size(width = 84.dp, height = 120.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(frame),
    ) {
        when (mode) {
            ReadingMode.NOTIFICATION -> {
                // The app's list, one row highlighted: tap -> the app opens.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    repeat(4) { index ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(12.dp)
                                .slab(
                                    RoundedCornerShape(3.dp),
                                    if (index == 1) accent
                                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                                )
                        )
                    }
                }
            }
            ReadingMode.SHEET -> {
                // A chat behind, the half-screen sheet over its bottom half.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 44.dp, height = 14.dp)
                            .slab(RoundedCornerShape(4.dp), chat)
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.End)
                            .size(width = 32.dp, height = 14.dp)
                            .slab(RoundedCornerShape(4.dp), chat)
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(56.dp)
                        .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                        .background(panel)
                        .padding(6.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Box(
                            modifier = Modifier
                                .size(width = 16.dp, height = 3.dp)
                                .slab(
                                    RoundedCornerShape(2.dp),
                                    MaterialTheme.colorScheme.outlineVariant,
                                )
                                .align(Alignment.CenterHorizontally)
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .slab(
                                    RoundedCornerShape(2.dp),
                                    MaterialTheme.colorScheme.surfaceContainerHighest,
                                )
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(0.7f)
                                .height(5.dp)
                                .slab(
                                    RoundedCornerShape(2.dp),
                                    MaterialTheme.colorScheme.surfaceContainerHighest,
                                )
                        )
                    }
                }
            }
            ReadingMode.BUBBLE -> {
                // The floating head with its notification dot, and the
                // expanded bubble panel behind it.
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(30.dp, 40.dp)
                        .slab(RoundedCornerShape(8.dp), panel)
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                        .size(24.dp)
                        .slab(CircleShape, accent)
                )
            }
        }
    }
}
