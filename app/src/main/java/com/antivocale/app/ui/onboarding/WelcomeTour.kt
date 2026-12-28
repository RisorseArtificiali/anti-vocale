package com.antivocale.app.ui.onboarding

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.antivocale.app.R
import com.antivocale.app.ui.TestTags
import com.svenjacobs.reveal.RevealOverlayArrangement
import com.svenjacobs.reveal.RevealOverlayScope
import com.svenjacobs.reveal.RevealState
import com.svenjacobs.reveal.revealable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The welcome tour's step table (TASK-491, reveal-based coach marks over the
 * real UI): each step names the actual element it explains, in the order a
 * first-time user needs it (model first, then the share flow, then the
 * browse alternative) and carries its card's title/body strings (every
 * entry's strings are real: the text steps render them in
 * [TourOverlayCard], the picker step in [ReadingModeTourCard], both through
 * [TourCardScaffold]). The tour is shown ONCE per install
 * (PreferencesManager.onboardingCompleted, never version-keyed).
 */
enum class TourStep(val key: String, val titleRes: Int, val bodyRes: Int) {
    /** Overlay-only welcome: what the app is and the privacy stance. */
    Welcome(
        "tour_welcome",
        R.string.tour_title_welcome, R.string.tour_body_welcome,
    ),

    /** The Models tab: download a model first. */
    ModelsTab(
        "tour_models_tab",
        R.string.tour_title_models, R.string.tour_body_models,
    ),

    /** The History tab: share a voice message from any messenger. */
    HistoryTab(
        "tour_history_tab",
        R.string.tour_title_history, R.string.tour_body_history,
    ),

    /** The browse FAB on History: pick a local file instead. */
    BrowseFab(
        "tour_browse_fab",
        R.string.tour_title_browse, R.string.tour_body_browse,
    ),

    /** TASK-1210: the reading-mode picker (drawn miniatures, in-tour
     *  choice; the card is [ReadingModeTourCard], not the text card). */
    ReadingMode(
        "tour_reading_mode",
        R.string.tour_title_reading_mode, R.string.tour_body_reading_mode,
    ),
    ;

    /** The step after this one, null on the last: the ONE next-step
     *  derivation (TASK-1315). MainScreen's overlay tap, the text card's
     *  Next and the debug SPI's `tour` op all read it, so a future step
     *  insertion changes one line, not three. */
    fun nextOrNull(): TourStep? = entries.getOrNull(ordinal + 1)
}

/** TASK-1029: the bound on waiting for a step's revealable to register.
 *  The normal case settles within the same frame (layout follows apply);
 *  this is only the escape hatch for a key that never appears. */
internal const val TOUR_REVEAL_REGISTRATION_TIMEOUT_MS = 2_000L

/**
 * TASK-1029: [RevealState.reveal] throws the moment the key has not
 * registered, and a revealable registers in onGloballyPositioned (the
 * frame's LAYOUT pass) while the tour's LaunchedEffect body runs in the
 * apply phase. A tab the effect switched to this frame has composed but
 * not laid out, so a rapid step mash (two advances coalescing into one
 * frame) crashed the tour with "Revealable with key not found"
 * (Crashlytics 1.16.1, Huawei Android 8.1). Waits for the registration
 * instead, bounded: a key that never appears skips the reveal (the coach
 * card still shows over the last cutout) instead of crashing.
 */
internal suspend fun RevealState.revealWhenRegistered(key: String) {
    withTimeoutOrNull(TOUR_REVEAL_REGISTRATION_TIMEOUT_MS) {
        snapshotFlow { containsRevealable(key) }.first { it }
    } ?: run {
        // Loud, not silent: pre-fix a bad key crashed into Crashlytics;
        // the skip must stay diagnosable (a floating card over the wrong
        // cutout would otherwise have no breadcrumb at all).
        android.util.Log.w(
            "WelcomeTour", "Tour revealable never registered within " +
                "${TOUR_REVEAL_REGISTRATION_TIMEOUT_MS}ms: $key (skipping the reveal)")
        return
    }
    reveal(key)
}

/**
 * The tour card chrome (TASK-1210, extracted from [TourOverlayCard] so the
 * reading-mode picker card wears the SAME maintained surface, title/body
 * pair, and action row instead of a drifting copy): title, body, the
 * step-specific [content] slot, then the action row.
 */
@Composable
internal fun TourCardScaffold(
    step: TourStep,
    primaryLabelRes: Int,
    modifier: Modifier = Modifier,
    onPrimary: () -> Unit,
    onSkip: () -> Unit,
    content: @Composable () -> Unit = {},
) {
    Surface(
        // TASK-1159 slice E: the card and its two controls are the tour's
        // scripted surface (the step state is composable-local in
        // MainScreen, so advancement is a tap on these tags, never an op).
        // The overlay composes under the MainActivity root, whose debug
        // resource-id flag covers it; a plain testTag suffices.
        modifier = modifier.padding(16.dp).testTag(TestTags.tourCard(step.key)),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp,
    ) {
        Column(
            // Review round on TASK-1210: scrollable so a tall card (the
            // picker with its miniatures) stays operable in split-screen
            // and small-height viewports instead of clipping Done/Skip
            // below the fold; inert for the short text cards.
            modifier = Modifier
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(step.titleRes),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(step.bodyRes),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            content()
            // Same row, deliberately different aspect: the filled primary
            // button advances the tour flow, the outlined one exits it
            // (maintainer request 2026-09-14 - the old Skip was a small text
            // button below Next and read as a second step of the same flow).
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onPrimary,
                    colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier.weight(1f).testTag(TestTags.tourNext(step.key)),
                ) {
                    Text(stringResource(primaryLabelRes))
                }
                OutlinedButton(
                    onClick = onSkip,
                    modifier = Modifier.testTag(TestTags.tourSkip(step.key)),
                ) {
                    Text(
                        stringResource(R.string.tour_skip),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

/** The coach-mark card for one step: title, body, Next/Done + Skip. */
@Composable
fun TourOverlayCard(
    step: TourStep,
    isLast: Boolean,
    modifier: Modifier = Modifier,
    onNext: () -> Unit,
    onSkip: () -> Unit,
) {
    TourCardScaffold(
        step = step,
        primaryLabelRes = if (isLast) R.string.tour_done else R.string.tour_next,
        modifier = modifier,
        onPrimary = onNext,
        onSkip = onSkip,
    )
}

/**
 * Placement for the explanatory card (the overlayContent scope's align
 * extension): under the tab-row revealables so the card sits in the wide
 * content area, and above the bottom FAB revealable. Horizontal centering
 * keeps the card readable on both tab positions; confineWidth=false lets
 * the card span the screen width rather than the cutout's width.
 */
fun tourCardModifier(scope: RevealOverlayScope, step: TourStep): Modifier = with(scope) {
    when (step) {
        // Bottom = the card's top edge lands at the revealable's bottom, so:
        // under the tab-row cutouts (they sit at the top of the screen),
        // which is also the Welcome step's cutout (TASK-508: the whole
        // TabRow, not the app title - the title's cutout made the card land
        // on top of the tabs). Horizontal centering keeps the card readable;
        // confineWidth=false lets it span the screen width instead of the
        // cutout's width.
        TourStep.Welcome, TourStep.ModelsTab, TourStep.HistoryTab,
        TourStep.ReadingMode ->
            Modifier.align(verticalArrangement = RevealOverlayArrangement.Bottom, confineWidth = false)
        // Top = the card's bottom edge lands at the revealable's top: above
        // the bottom-right FAB cutout, in the lower-center content area.
        TourStep.BrowseFab ->
            Modifier.align(verticalArrangement = RevealOverlayArrangement.Top, confineWidth = false)
    }
}

/** Shared cutout padding for every tour revealable. */
private val TOUR_CUTOUT_PADDING = PaddingValues(12.dp)

/**
 * The ONE cutout style for the tour's revealables (TASK-508 review): a 2dp
 * primary border + uniform padding, so the lit window reads identically on
 * every step. Three hand-copied BorderStroke blocks is exactly how the FAB
 * step ended up the only one without a border.
 */
@Composable
fun Modifier.tourRevealable(key: String, state: RevealState): Modifier {
    val primary = MaterialTheme.colorScheme.primary
    val border = remember(primary) { BorderStroke(2.dp, primary) }
    return this.revealable(
        key = key,
        state = state,
        borderStroke = border,
        padding = TOUR_CUTOUT_PADDING,
    )
}
