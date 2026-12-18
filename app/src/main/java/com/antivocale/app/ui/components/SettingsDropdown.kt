package com.antivocale.app.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.graphics.lerp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected

/**
 * A reusable dropdown selector for settings screens.
 *
 * Wraps ExposedDropdownMenuBox with a read-only TextField and a menu of options.
 * Each option displays a check icon when selected.
 *
 * @param T the type of option values
 * @param currentValue the currently selected value (used for check icon comparison)
 * @param options the list of selectable options
 * @param currentValueDisplay the text to display in the TextField for the current value
 * @param optionDisplay maps an option to its display text in the dropdown menu
 * @param onOptionSelected called when the user selects an option
 * @param label the label text shown above the TextField
 * @param enabled whether the dropdown is interactive
 * @param optionKey extracts a comparison key from an option and the current value,
 *   used to determine which option gets the check icon. Defaults to [Any.equals].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <T> SettingsDropdown(
    currentValue: T,
    options: List<T>,
    currentValueDisplay: String,
    optionDisplay: @Composable (T) -> String,
    onOptionSelected: (T) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    optionKey: (T) -> Any = { it as Any }
) {
    var expanded by remember { mutableStateOf(false) }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = modifier
    ) {
        TextField(
            value = currentValueDisplay,
            onValueChange = {},
            readOnly = true,
            // TASK-756: the one-line guard on the value row (14 call sites
            // inherit; a long localized label no longer grows the field).
            // The outlined read-only counterpart is ReadOnlyDropdownField;
            // two visual variants on purpose, do not unify them.
            singleLine = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .menuAnchor()
                .fillMaxWidth(),
            enabled = enabled,
            // TASK-592 + maintainer rounds: an explicit tonal container so
            // selects read as controls at REST (unfocused) too. The theme
            // ramp's ceiling (surfaceContainerHighest) was still too subtle,
            // so the container lerps PAST it toward onSurface: +10 percent at
            // rest and disabled, +16 while focused (interaction feedback),
            // derived from the scheme so all six themes stay consistent. The
            // disabled state keeps the container (the transparent default
            // made disabled selects look like plain text again).
            colors = ExposedDropdownMenuDefaults.textFieldColors(
                focusedContainerColor = lerp(
                    MaterialTheme.colorScheme.surfaceContainerHighest,
                    MaterialTheme.colorScheme.onSurface, 0.16f),
                unfocusedContainerColor = lerp(
                    MaterialTheme.colorScheme.surfaceContainerHighest,
                    MaterialTheme.colorScheme.onSurface, 0.10f),
                // Code review: the disabled container drops the on-surface
                // lerp the resting state carries. The lerp darkens light
                // containers and lightens dark ones, BOTH the wrong
                // direction for the 0.72-alpha disabled text; the flat
                // tone passes the contract on both families and reads
                // flatter, which sells the disabled state.
                disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                focusedIndicatorColor = MaterialTheme.colorScheme.primary,
                unfocusedIndicatorColor = MaterialTheme.colorScheme.onSurfaceVariant,
                // The default label/trailing colors sit on primary (violet),
                // which the lightened container leaves low-contrast: the
                // label and the resting icon read on onSurface tones instead,
                // the value text already does.
                unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                focusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                unfocusedTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                // 2026-12-18 sweep: a capability gate (the transcription-
                // language select on non-conditioning models) can hold a
                // dropdown disabled until the user switches models; the
                // value text is read there, so it holds the same 4.5:1
                // bar as enabled text. The label and trailing icon ride
                // the same strength as their enabled counterparts; the
                // disabled reading comes from the flat container and the
                // muted bottom indicator.
                disabledTextColor = com.antivocale.app.ui.components.disabledContentColor(),
                disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                disabledTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.exposedDropdownSize()
        ) {
            options.forEach { option ->
                val isCurrent = optionKey(currentValue) == optionKey(option)
                DropdownMenuItem(
                    text = { Text(optionDisplay(option)) },
                    onClick = {
                        onOptionSelected(option)
                        expanded = false
                    },
                    // TASK-384: icon-only check is silent for talkback; selected announces it
                    modifier = if (isCurrent) Modifier.semantics { selected = true } else Modifier,
                    trailingIcon = if (isCurrent) {
                        { Icon(Icons.Default.Check, contentDescription = null) }
                    } else null
                )
            }
        }
    }
}
