package com.antivocale.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.antivocale.app.R
import com.antivocale.app.data.catalog.CatalogEntry
import com.antivocale.app.data.catalog.CatalogVariant
import com.antivocale.app.ui.MetricAward
import com.antivocale.app.ui.ModelCardMetrics
import com.antivocale.app.ui.ModelMetricScale

/**
 * The Models tab card lane's own metric text. TASK-1179 shipped a metric
 * comparison block (5-block histograms) and three bottom sheets here; the
 * maintainer's phone trial rejected the histogram section and TASK-1197
 * removed the block and its sheets, restoring the entry's description line.
 * What survives is the per-variant at-a-glance line and the category award
 * chips; the numbers come from [ModelCardMetrics] and nothing here invents a
 * value.
 */

private val MetricAward.labelRes: Int
    get() = when (this) {
        MetricAward.SPEED -> R.string.metric_award_speed
        MetricAward.ACCURACY -> R.string.metric_award_accuracy
        MetricAward.COMPACTNESS -> R.string.metric_award_compactness
        MetricAward.MULTILINGUAL -> R.string.metric_award_languages
    }

/** Category winner chip, the same idiom as the catalog's variant badge. TASK-1185: the container pair (not secondary/onSecondary) because the brand secondaries fail 4.5:1 with their on-colors in two schemes (Telegram light 2.65); the container pair passes in every theme without touching the brand primaries. */
@Composable
private fun MetricBadgeChip(award: MetricAward) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            text = stringResource(award.labelRes),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

/** The award chip (round 3 labels: "Most accurate" etc.) on the variant badge rows. */
@Composable
fun MetricAwardChip(award: MetricAward) {
    MetricBadgeChip(award)
}

/**
 * Round 5: the per-variant at-a-glance line (the round-3/4 mini bar strips
 * are GONE: the maintainer's trial found the unlabeled histograms obscure,
 * and the raw numbers were expert notation; "WER" needs a glossary and the
 * RTF figure was measured on a desktop, so on a phone card it reads as a
 * claim it cannot back). One labeled text line in plain language, inside
 * the border the maintainer asked for as the metrics intro:
 * accuracy as WORD accuracy (100-WER: higher-is-better, no glossary; the
 * exact WER lives in docs/quality-matrix.md), speed as a
 * LEVEL WORD from the same five bands ModelMetricScale uses. Round 7: the
 * SIZE is gone from the line (the description right above it already
 * prints the download size, so it was pure repetition and the part that
 * wrapped every strip to two lines) and an UNMEASURED variant renders
 * NOTHING (a size-only strip said only what the description already
 * said). INERT by design (no tap); wraps at large font scale. The strip
 * carries its own 8dp top padding, the outer breathing room the round-7
 * trial asked for, so an absent strip leaves no stray gap.
 */
@Composable
fun VariantMetricLine(
    entry: CatalogEntry,
    variant: CatalogVariant,
    modifier: Modifier = Modifier,
) {
    val metrics = remember(entry, variant) { ModelCardMetrics.forShownVariant(entry, variant) }
    val facts = metrics.facts ?: return
    // Resolved in the composable body (stringResource is not callable
    // inside collection-builder lambdas).
    val accuracyPart = stringResource(R.string.metric_accuracy_label) + " " + stringResource(
        R.string.metric_value_accuracy_percent,
        // Word accuracy: one decimal, locale digits, like WER.
        String.format(
            LocalConfiguration.current.locales[0],
            "%.1f",
            ModelMetricScale.wordAccuracyPercent(facts.werPercent),
        ),
    )
    val speedPart = stringResource(R.string.metric_speed_label) + " " +
        stringResource(speedLevelRes(metrics.rtfBlocks))
    Surface(
        modifier = modifier.fillMaxWidth().padding(top = 8.dp),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text = accuracyPart + " · " + speedPart,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
        )
    }
}

/**
 * The speed LEVEL word for a band (1..5), the same bands ModelMetricScale's
 * RTF scale uses. Pinned in ModelMetricsTest against a silent when-branch
 * inversion.
 */
@androidx.annotation.VisibleForTesting
internal fun speedLevelRes(level: Int): Int = when (level) {
    5 -> R.string.metric_speed_level_5
    4 -> R.string.metric_speed_level_4
    3 -> R.string.metric_speed_level_3
    2 -> R.string.metric_speed_level_2
    else -> R.string.metric_speed_level_1
}
