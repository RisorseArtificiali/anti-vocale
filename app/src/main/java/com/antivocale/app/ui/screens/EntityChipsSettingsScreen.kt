package com.antivocale.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.antivocale.app.R
import com.antivocale.app.ui.AppNavigation
import com.antivocale.app.ui.components.SectionCard
import com.antivocale.app.ui.components.SubPageScrollScaffold
import com.antivocale.app.ui.components.ToggleSettingCard
import com.antivocale.app.ui.viewmodel.SettingsViewModel

/**
 * TASK-1125 tranche 6: the entity-chips page (the N>=2 subpage rule; the
 * hub row lives in the tree). This tranche carries the MASTER SWITCH alone:
 * the addresses-with-the-model switch is deliberately absent, it would be a
 * command that controls nothing until the model pass is wired (tranche 7's
 * slice), so the page grows it then. The two notes carry the copy contract
 * the task's criteria name: everything runs on device, and the date-time
 * grammar is Italian-only for now.
 */
@Composable
internal fun EntityChipsSettingsScreen(
    viewModel: SettingsViewModel,
    initialScroll: AppNavigation.ScrollRequest? = null,
    onScrollConsumed: () -> Unit = {},
    onBack: () -> Unit,
) {
    val entityChipsEnabled by viewModel.entityChipsEnabled.collectAsState()
    SubPageScrollScaffold(
        titleRes = R.string.entity_chips_title,
        onBack = onBack,
        scrollRequest = initialScroll,
        onScrollConsumed = onScrollConsumed,
        bodySpacing = Arrangement.spacedBy(12.dp),
    ) { _ ->
        ToggleSettingCard(
            icon = Icons.Default.TouchApp,
            title = stringResource(R.string.entity_chips_master_title),
            description = stringResource(R.string.entity_chips_master_description),
            checked = entityChipsEnabled,
            onCheckedChange = { enabled -> viewModel.saveEntityChipsEnabled(enabled) },
        )
        SectionCard(
            icon = Icons.AutoMirrored.Filled.Notes,
            title = stringResource(R.string.entity_chips_title),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.entity_chips_on_device_note),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = stringResource(R.string.entity_chips_italian_only_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
