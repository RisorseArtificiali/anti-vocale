package com.antivocale.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.antivocale.app.BuildConfig
import com.antivocale.app.R
import com.antivocale.app.ui.AppNavigation
import com.antivocale.app.ui.WhatsNewLink

/**
 * TASK-929: the What's-New dialog, one shape for both entry points (the
 * update auto-popup from MainScreen and the Feedback & About hub card).
 * The lines are the store listing's bullets verbatim, so the • markers
 * stay, and a long section scrolls (some releases list ten fixes).
 *
 * TASK-1212: the update popup additionally offers [links], one deep link
 * per new feature a Settings surface controls (see
 * [com.antivocale.app.ui.WhatsNewLinks]); the hub-card entry point passes
 * them EMPTY explicitly and renders exactly the old shape (no defaults:
 * every call site states its link posture, so popup-only stays greppable).
 */
@Composable
fun WhatsNewDialog(
    notes: List<String>,
    links: List<WhatsNewLink>,
    onOpenLink: (AppNavigation.Destination) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.whats_new_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = BuildConfig.VERSION_NAME,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                notes.forEach { line ->
                    Text(text = line, style = MaterialTheme.typography.bodyMedium)
                }
                if (links.isNotEmpty()) {
                    HorizontalDivider(
                        modifier = Modifier.padding(top = 4.dp),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                    links.forEach { link ->
                        TextButton(
                            onClick = { onOpenLink(link.destination) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(link.labelRes),
                                modifier = Modifier.weight(1f),
                                textAlign = TextAlign.Start,
                            )
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = null,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.dismiss)) }
        },
    )
}
