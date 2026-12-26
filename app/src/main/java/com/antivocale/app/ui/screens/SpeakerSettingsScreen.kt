package com.antivocale.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.antivocale.app.R
import com.antivocale.app.transcription.diarization.SpeakerSensitivity
import com.antivocale.app.ui.TestTags
import com.antivocale.app.ui.AppNavigation
import com.antivocale.app.ui.viewmodel.SettingsViewModel
import com.antivocale.app.ui.tabs.SpeakerIdentitiesCard
import com.antivocale.app.ui.components.SectionCard
import com.antivocale.app.ui.components.SettingsHubCard
import com.antivocale.app.ui.components.ToggleSettingCard
import com.antivocale.app.ui.components.SubPageScrollScaffold

/**
 * The diarization secondary page (maintainer decision 2026-09-30: related
 * settings for one feature move off the main tree to reduce its length).
 * Holds the speaker-labels toggle, the sensitivity group while labels are
 * on, and, while the default-off speaker-ID privacy gate is on, the
 * named-identities card. The cards are the SAME composables the main tree
 * used (moved, not duplicated). SEARCH COMPATIBILITY CONTRACT (maintainer
 * constraint, same decision): the main-tree hub card's registry vocabulary
 * is the UNION of the hub's own strings and every child's strings, with
 * res() state-gated to the children's visibility, so a query that used to
 * match a child card now surfaces the hub that opens onto it, and a card
 * the page would not render (the identities gate off) never counts as a
 * match.
 */
@Composable
fun SpeakerSettingsScreen(
    viewModel: SettingsViewModel,
    speakerIdEnabled: Boolean,
    initialScroll: AppNavigation.ScrollRequest? = null,
    onScrollConsumed: () -> Unit = {},
    onBack: () -> Unit,
) {
    val speakerLabelsEnabled by viewModel.speakerLabelsEnabled.collectAsStateWithLifecycle()
    val speakerSensitivity by viewModel.speakerSensitivity.collectAsStateWithLifecycle()
    val speakerLabelsTitle = stringResource(R.string.speaker_labels_title)
    val speakerLabelsSummary = stringResource(R.string.speaker_labels_description)

    // TASK-752: the shared sub-page scaffold owns the nav-bar inset and
    // the header at the standard margin; this body only owns its scroll.
    SubPageScrollScaffold(
        titleRes = R.string.speaker_settings_title,
        onBack = onBack,
        scrollRequest = initialScroll,
        onScrollConsumed = onScrollConsumed,
    ) { _ ->
            ToggleSettingCard(
                icon = Icons.Default.RecordVoiceOver,
                title = speakerLabelsTitle,
                description = speakerLabelsSummary,
                checked = speakerLabelsEnabled,
                onCheckedChange = { enabled ->
                    viewModel.saveSpeakerLabelsEnabled(enabled)
                }
            )
            // TASK-1095: the diarization knob group (sensitivity now;
            // TASK-1085's precision mode joins later). Relevance-gated:
            // the stepper renders only while the speaker pass can run.
            if (speakerSensitivityGroupVisible(speakerLabelsEnabled)) {
                SpeakerSensitivityCard(
                    current = speakerSensitivity,
                    onSelect = { viewModel.saveSpeakerSensitivity(it) },
                )
            }
            // TASK-670 (GH #83): named speaker identities, still gated by
            // the default-off privacy gate; the gate's flag is threaded
            // from the tab so the visibility rule is unchanged.
            if (speakerIdEnabled) {
                SpeakerIdentitiesCard(viewModel)
            }
    }
}

/**
 * TASK-1095 relevance gate: the sensitivity group renders only while the
 * speaker pass can run (labels enabled); the pass never runs otherwise,
 * so an always-visible knob would tax the non-diarization majority of
 * runs. Pinned by unit test.
 */
internal fun speakerSensitivityGroupVisible(speakerLabelsEnabled: Boolean): Boolean =
    speakerLabelsEnabled

/** TASK-1095: the 3-step sensitivity picker (conservative/balanced/aggressive). */
@Composable
private fun SpeakerSensitivityCard(
    current: SpeakerSensitivity,
    onSelect: (SpeakerSensitivity) -> Unit,
) {
    SectionCard(
        icon = Icons.Default.Tune,
        title = stringResource(R.string.speaker_sensitivity_group_title),
        description = stringResource(R.string.speaker_sensitivity_group_description),
    ) {
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SpeakerSensitivity.entries.forEach { step ->
                FilterChip(
                    // TASK-1159 slice C: the step's name is the same
                    // vocabulary op=set speaker_sensitivity validates, so
                    // the tag and the key cannot drift.
                    selected = step == current,
                    onClick = { onSelect(step) },
                    label = { Text(stringResource(step.labelRes())) },
                    modifier = Modifier.testTag(TestTags.speakerSensitivityChip(step.name)),
                )
            }
        }
    }
}

private fun SpeakerSensitivity.labelRes(): Int = when (this) {
    SpeakerSensitivity.CONSERVATIVE -> R.string.speaker_sensitivity_conservative
    SpeakerSensitivity.BALANCED -> R.string.speaker_sensitivity_balanced
    SpeakerSensitivity.AGGRESSIVE -> R.string.speaker_sensitivity_aggressive
}
