package com.antivocale.app.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.antivocale.app.R

/**
 * TASK-1339 AC#3c: the ONE composable rendering the variant-switch
 * provenance note (the switchedToSibling class: the chosen variant was
 * damaged, the load moved to another installed copy). Every Compose
 * surface that shows a transcript whose text a sibling model produced
 * renders the mark through this component, so no two surfaces can drift
 * onto different wordings; the result notification rides the same string
 * key (R.string.history_variant_switched) through its subText, and the
 * row's flag stays the single persisted fact both read.
 *
 * TASK-909/904 origin (GH #128's "the row is the durable surface"
 * rationale); TASK-1339 relocated the History card's copy from the
 * metadata tail to sit beside the result block it qualifies.
 */
@Composable
fun VariantSwitchedNote(modifier: Modifier = Modifier) {
    Text(
        text = stringResource(R.string.history_variant_switched),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/**
 * TASK-1409 B2 (criterion 3): the engine-fallback provenance note (the
 * engineFallbackFrom class: the requested engine could not serve the note,
 * another installed one decoded it). The same one-composable discipline as
 * [VariantSwitchedNote] above: every Compose surface rendering a transcript
 * another engine produced shows the mark through this component. The
 * string names TinyASR (today's only fallback-producing backend, its
 * criterion); a future second engine adds its own string keyed on the
 * stored id, never a reworded reuse of this one.
 */
@Composable
fun EngineFallbackNote(modifier: Modifier = Modifier) {
    Text(
        text = stringResource(R.string.history_engine_fallback_note),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}
