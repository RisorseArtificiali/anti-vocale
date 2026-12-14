package com.antivocale.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.antivocale.app.R
import com.antivocale.app.data.HfUrls
import com.antivocale.app.data.catalog.CatalogEntry
import com.antivocale.app.data.catalog.CatalogVariant
import com.antivocale.app.transcription.CatalogVariantUi
import com.antivocale.app.ui.MetricAward
import com.antivocale.app.ui.MetricAwards
import com.antivocale.app.ui.ModelMetricScale
import com.antivocale.app.ui.VariantMetricPlacement
import com.antivocale.app.ui.ModelCardMetrics
import com.antivocale.app.ui.ModelQualityFacts
import com.antivocale.app.util.FeedbackHelper
import com.antivocale.app.util.LanguageNames

/**
 * TASK-1179: the 5-block metric comparison that replaces the marketing claim
 * text on the Models tab entry cards. Visual spec: the maintainer-approved
 * playground (/tmp/av-model-cards-playground.html, "serie" style): 5 blocks
 * per metric (filled = primary, empty = surface), the exact measured number
 * beside, chevron + ripple on the tappable rows (languages, accuracy, speed).
 *
 * All numbers come from [ModelCardMetrics.forEntry] (the entry's default
 * variant) and the badge set from MetricAwards; nothing here invents a value.
 */

/** The docs/quality-matrix.md page the benchmark sheets link to. */
private const val QUALITY_MATRIX_URL =
    "https://github.com/RisorseArtificiali/anti-vocale/blob/main/docs/quality-matrix.md"

/** Which metric a benchmark detail sheet explains. */
enum class BenchmarkDetail { ACCURACY, SPEED }

private val BenchmarkDetail.labelRes: Int
    get() = when (this) {
        BenchmarkDetail.ACCURACY -> R.string.metric_accuracy_label
        BenchmarkDetail.SPEED -> R.string.metric_speed_label
    }

private val BenchmarkDetail.bodyRes: Int
    get() = when (this) {
        BenchmarkDetail.ACCURACY -> R.string.metric_sheet_bench_accuracy_text
        BenchmarkDetail.SPEED -> R.string.metric_sheet_bench_speed_text
    }

/**
 * The card's value line for this metric; null facts render the not-available
 * marker. Number formatting goes through the OBSERVED app locale
 * (LocalConfiguration), so a locale change recomposes the value lines.
 * WER shows one decimal (the playground spec; 40 clips per cell make a
 * second decimal noise), RTF keeps two.
 */
@Composable
private fun BenchmarkDetail.valueText(facts: ModelQualityFacts?): String {
    val raw = when (this) {
        BenchmarkDetail.ACCURACY -> facts?.werPercent
        BenchmarkDetail.SPEED -> facts?.medianRtf
    }
    return raw?.let {
        val pattern = if (this == BenchmarkDetail.ACCURACY) "%.1f" else "%.2f"
        val formatted = String.format(LocalConfiguration.current.locales[0], pattern, it)
        stringResource(
            if (this == BenchmarkDetail.ACCURACY) R.string.metric_value_wer else R.string.metric_value_rtf,
            formatted,
        )
    } ?: stringResource(R.string.metric_not_available)
}

private val MetricAward.labelRes: Int
    get() = when (this) {
        MetricAward.SPEED -> R.string.metric_award_speed
        MetricAward.ACCURACY -> R.string.metric_award_accuracy
        MetricAward.COMPACTNESS -> R.string.metric_award_compactness
        MetricAward.MULTILINGUAL -> R.string.metric_award_languages
    }

@Composable
fun ModelMetricComparisonBlock(
    entry: CatalogEntry,
    /** The variant whose numbers the card describes (the shown one, review round 1). */
    shownVariant: CatalogVariant,
    /** Round 3: where the metrics draw (a pure function of the shown variants). */
    placement: VariantMetricPlacement,
    onOpenLanguages: () -> Unit,
    onOpenBenchmark: (BenchmarkDetail) -> Unit,
    onOpenModelCard: () -> Unit,
    /** Entries the current BUILD hides (stub whistle, runner-less Cohere); their badges go unawarded. */
    visibleEntryIds: Set<String>? = null,
    modifier: Modifier = Modifier,
) {
    val metrics = remember(entry, shownVariant) { ModelCardMetrics.forShownVariant(entry, shownVariant) }
    // Variant-level awards (round 3): the header carries chips only on
    // single-variant cards; multi-variant cards badge the variant rows.
    val awards = remember(entry, shownVariant) {
        MetricAwards.forVariant(entry.id, shownVariant.name, visibleEntryIds)
    }
    if (placement == VariantMetricPlacement.PER_VARIANT) {
        // Round 5: differing tuples -> the header keeps only the languages
        // row, now a PLAIN tappable row (the maintainer's trial verdict: a
        // lone histogram on the languages line "non ha senso, crea solo
        // confusione"; a scale reads only among the other scales); each
        // variant row carries the labeled at-a-glance line, and the
        // model-card entry rides inline (no standalone 48dp icon row).
        Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                MetricScaleRow(
                    label = stringResource(R.string.metric_languages_label),
                    blocks = null,
                    value = String.format(
                        LocalConfiguration.current.locales[0], "%d", metrics.languageCount),
                    onClick = onOpenLanguages,
                )
            }
            MetricCardIconButton(onOpenModelCard)
        }
        return
    }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // Unmeasured accuracy/speed render OUTLINED segments and no tap: on
        // a more-is-better scale, zero filled blocks would read as "worst"
        // when the truth is "not measured"; the tap would only open a sheet
        // whose first line is the not-available marker. Languages stay
        // tappable (a catalog fact, always real).
        MetricScaleRow(
            label = stringResource(R.string.metric_accuracy_label),
            blocks = metrics.werBlocks,
            value = BenchmarkDetail.ACCURACY.valueText(metrics.facts),
            unmeasured = !metrics.measured,
            onClick = if (metrics.measured) {
                { onOpenBenchmark(BenchmarkDetail.ACCURACY) }
            } else null,
        )
        MetricScaleRow(
            label = stringResource(R.string.metric_speed_label),
            blocks = metrics.rtfBlocks,
            value = BenchmarkDetail.SPEED.valueText(metrics.facts),
            unmeasured = !metrics.measured,
            onClick = if (metrics.measured) {
                { onOpenBenchmark(BenchmarkDetail.SPEED) }
            } else null,
        )
        MetricScaleRow(
            label = stringResource(R.string.metric_size_label),
            blocks = metrics.compactnessBlocks,
            value = stringResource(R.string.metric_value_mb, metrics.sizeMb),
            onClick = null,
        )
        MetricScaleRow(
            label = stringResource(R.string.metric_languages_label),
            blocks = metrics.languageBlocks,
            // Locale-aware digits, the same treatment WER and MB get.
            value = String.format(LocalConfiguration.current.locales[0], "%d", metrics.languageCount),
            onClick = onOpenLanguages,
        )
        if (placement == VariantMetricPlacement.SINGLE_VARIANT && awards.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                awards.forEach { award -> MetricBadgeChip(award) }
            }
        }
        if (placement != VariantMetricPlacement.PER_VARIANT) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                // The info affordance (TASK-1179 AC#3): opens the model-card
                // sheet with the HuggingFace link derived from source.repo.
                // OpenInNew, not Info: whisper's card header already carries
                // an Info button (the speed-comparison dialog) and two
                // identical icons with different actions would read as one
                // control.
                MetricCardIconButton(onOpenModelCard)
            }
        }
    }
}

/** The model-card sheet entry point (TASK-1179 AC#3). */
@Composable
private fun MetricCardIconButton(onOpenModelCard: () -> Unit) {
    IconButton(onClick = onOpenModelCard) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.OpenInNew,
            contentDescription = stringResource(R.string.metric_info_open),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}

/**
 * One metric row: fixed-width label, 5 ascending blocks, value, chevron when
 * tappable. Round 5: [blocks] == null renders a PLAIN row (no scale) for the
 * languages line on PER_VARIANT cards.
 */
@Composable
private fun MetricScaleRow(
    label: String,
    blocks: Int?,
    value: String,
    unmeasured: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val rowDescription = "$label: $value"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // Round 3: ONE min height for all four rows (mixed heights read
            // as misalignment), and the chevron slot is RESERVED on inert
            // rows (a Spacer, no semantics) so the value column's right
            // edge sits at the same x on every row.
            .heightIn(min = 32.dp)
            // One TalkBack node per row (label + value merged) on every row,
            // clickable or not; the bar itself is decoration.
            .semantics(mergeDescendants = true) { contentDescription = rowDescription }
            .let { base ->
                if (onClick != null) base.clickable(role = Role.Button, onClick = onClick) else base
            },
        // Round 5 (Fable's split): the chevron is a SIBLING of the baseline
        // group, centered on the row box by this alignment; the typographic
        // trio aligns itself on the text baseline inside. Neither rule can
        // disturb the other (the round-4 attempt to make the chevron a
        // baseline participant fought the alignBy providers and lost).
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier
                    // Playground spec is 84dp (Italian labels); 104dp keeps the
                    // longest locale labels (de "Geschwindigkeit") on one line.
                    .width(104.dp)
                    .alignByBaseline(),
            )
            if (blocks != null) {
                MetricStaircase(
                    blocks = blocks,
                    unmeasured = unmeasured,
                    // The bar group's alignment line is its BOTTOM edge: the
                    // tallest segment's floor sits on the shared text baseline.
                    modifier = Modifier
                        .weight(1f)
                        .alignBy { it.measuredHeight },
                )
            } else {
                // Plain row: no scale, the space between label and value.
                Spacer(modifier = Modifier.weight(1f))
            }
            Text(
                text = value,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    // Min-width, never fixed: a fixed slot clips or wraps at
                    // large font scale (round 3).
                    .widthIn(min = 58.dp)
                    .alignByBaseline(),
            )
        }
        if (onClick != null) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        } else {
            // The reserved slot: geometry only, no semantics, no ripple.
            Spacer(modifier = Modifier.size(18.dp))
        }
    }
}

/** One block: filled/empty by color, or border-only when [outlined] (unmeasured). */
@Composable
private fun ScaleSegment(height: Dp, width: Dp, color: Color, outlined: Boolean = false) {
    val shape = RoundedCornerShape(2.dp)
    Box(
        modifier = Modifier
            .size(width = width, height = height)
            .then(
                if (outlined) Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
                else Modifier.background(color = color, shape = shape)
            ),
    )
}

/**
 * The 5-segment staircase (round-4 geometry), shared since round 6 by the
 * card rows and the benchmark sheet's variant comparison. Bottom INSIDE the
 * group: without it the Row defaults to Top and the staircase hangs from a
 * common top edge (pixel-proven on rambler-36). Unmeasured: all five
 * segments border-only, so the empty scale reads "not measured", never
 * "worst on the board". Round 4 (Fable): the family header sits ON
 * surfaceVariant and the values on surface, so no container token stays
 * visible on both; the empties use a container-independent alpha of
 * onSurfaceVariant, clearly lesser than primary. Alpha 0.3, not 0.2: two
 * independent vision passes on the emulator crop called 0.2
 * faint-to-invisible.
 */
@Composable
private fun MetricStaircase(blocks: Int, unmeasured: Boolean, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        // Round 4: narrow segments (7dp) with a taller ramp, so each block
        // reads width:height ~1:2+ and the group reads as a VERTICAL
        // staircase, not horizontal dashes.
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        val filledColor = MaterialTheme.colorScheme.primary
        // TASK-1183 (audit finding): the round-4 onSurfaceVariant@0.3 alpha
        // failed WCAG 3:1 in all six schemes (1.55-2.19; alpha cannot fix
        // it, the blend converges to the background). The empty segments
        // now use the full `outline` role, pinned to the material3 baseline
        // in Theme.kt: it passes 3:1 on both surface and surfaceVariant in
        // every theme (3.24-5.64) while reading clearly lesser than the
        // primary fill, and stays distinct from the unmeasured
        // border-only look.
        val emptyColor = MaterialTheme.colorScheme.outline
        listOf(8.dp, 13.dp, 18.dp, 23.dp, 28.dp).forEachIndexed { index, height ->
            ScaleSegment(
                height = height,
                width = 7.dp,
                color = if (!unmeasured && index < blocks) filledColor else emptyColor,
                outlined = unmeasured,
            )
        }
    }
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

/** The award chip (round 3 labels: "Most accurate" etc.), shared by the header and the variant title rows. */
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
 * exact WER and its definition stay in the benchmark sheet), speed as a
 * LEVEL WORD from the same five bands the block scale uses, size bare
 * ("640 MB" explains itself). Unmeasured variants carry only the size,
 * the honest rendering of nothing-to-say, replacing the round-3
 * "non misurato" tag. INERT by design (no tap); wraps at large font scale.
 */
@Composable
fun VariantMetricLine(
    entry: CatalogEntry,
    variant: CatalogVariant,
    modifier: Modifier = Modifier,
) {
    val metrics = remember(entry, variant) { ModelCardMetrics.forShownVariant(entry, variant) }
    // Resolved in the composable body (stringResource is not callable
    // inside collection-builder lambdas): measured facts become plain
    // language, the size is always real. measured == (facts != null), so
    // one null check carries both (code-review round 5).
    val accuracyPart = metrics.facts?.let { facts ->
        stringResource(R.string.metric_accuracy_label) + " " + stringResource(
            R.string.metric_value_accuracy_percent,
            // Word accuracy: one decimal, locale digits, like WER.
            String.format(
                LocalConfiguration.current.locales[0],
                "%.1f",
                ModelMetricScale.wordAccuracyPercent(facts.werPercent),
            ),
        )
    }
    val speedPart = accuracyPart?.let {
        stringResource(R.string.metric_speed_label) + " " +
            stringResource(speedLevelRes(metrics.rtfBlocks))
    }
    val sizePart = stringResource(R.string.metric_value_mb, metrics.sizeMb)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text = listOfNotNull(accuracyPart, speedPart, sizePart).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
        )
    }
}

/**
 * The speed LEVEL word for a band (1..5), the same bands the block scale
 * uses. Pinned in ModelMetricsTest against a silent when-branch inversion.
 */
@androidx.annotation.VisibleForTesting
internal fun speedLevelRes(level: Int): Int = when (level) {
    5 -> R.string.metric_speed_level_5
    4 -> R.string.metric_speed_level_4
    3 -> R.string.metric_speed_level_3
    2 -> R.string.metric_speed_level_2
    else -> R.string.metric_speed_level_1
}

// ==================== bottom sheets ====================

/** Which sheet the Models tab metric block has open; [MetricSheetHost] hosts all. */
sealed interface ModelMetricSheet {
    data object Languages : ModelMetricSheet
    data object ModelCard : ModelMetricSheet
    /** Which benchmark details the sheet shows (one per row tap, both from the model-card row). */
    data class Benchmark(val details: List<BenchmarkDetail>) : ModelMetricSheet
}

/**
 * TASK-1179 AC#3: ONE ModalBottomSheet hosting every metric sheet; moving
 * from the model-card sheet to languages/benchmark swaps the CONTENT (no
 * hide-then-show double animation), and the body scrolls so the biggest
 * lists (105 codes, grouped variants) stay reachable to the tail.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MetricSheetHost(
    sheet: ModelMetricSheet?,
    entry: CatalogEntry,
    shownVariant: CatalogVariant,
    /** The card title: the family's, or the single shown variant's own. */
    titleResId: Int,
    titleFormatArgs: List<Any>,
    onDismiss: () -> Unit,
    onOpenSheet: (ModelMetricSheet) -> Unit,
) {
    val opened = sheet ?: return
    ModalBottomSheet(onDismissRequest = onDismiss) {
        when (opened) {
            ModelMetricSheet.Languages -> MetricSheetBody(
                title = stringResource(R.string.metric_sheet_languages_title),
            ) { LanguagesContent(entry, shownVariant) }
            ModelMetricSheet.ModelCard -> MetricSheetBody(
                title = placeholderAwareStringResource(titleResId, titleFormatArgs),
            ) { CardContent(entry, shownVariant, onOpenSheet) }
            is ModelMetricSheet.Benchmark -> MetricSheetBody(
                title = benchmarkSheetTitle(opened.details),
            ) { BenchmarkContent(entry, shownVariant, opened.details) }
        }
    }
}

/** The three sheets share one scaffold: handle + title + padded SCROLLING body. */
@Composable
private fun MetricSheetBody(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(text = title, style = MaterialTheme.typography.titleLarge)
        content()
    }
}

@Composable
private fun benchmarkSheetTitle(details: List<BenchmarkDetail>): String =
    if (details.size == 1) {
        stringResource(details.single().labelRes)
    } else {
        stringResource(R.string.metric_sheet_bench_title)
    }

/**
 * The languages body: the shown variant's effective ISO list first, then
 * the other variants grouped by identical list (the Whisper family:
 * turbo/medium/small share one list, distil-IT has its own). Group headers
 * use localized variant titles and the plural count, not raw catalog ids.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LanguagesContent(entry: CatalogEntry, shownVariant: CatalogVariant) {
    val groups = remember(entry, shownVariant) { languageGroupsFor(entry, shownVariant) }
    if (groups.isEmpty()) {
        Text(
            text = stringResource(R.string.metric_sheet_lang_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    groups.forEachIndexed { index, group ->
        // map is inline, so the composable title resolve is legal inside it
        // (joinToString is not); the names only ever come from
        // entry.variants, so the resolve cannot miss.
        val names = group.variantNames
            .map { name -> CatalogVariantUi.of(entry.id, name).titleRes() }
            .joinToString()
        val countText = pluralStringResource(
            R.plurals.model_info_languages_count,
            group.codes.size,
            group.codes.size,
        )
        val header = when {
            index == 0 -> stringResource(R.string.metric_sheet_lang_shown, names, countText)
            group.sameAsShown -> stringResource(R.string.metric_sheet_lang_same, names)
            else -> stringResource(R.string.metric_sheet_lang_other, names, countText)
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = header,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                group.codes.forEach { code -> LanguageCodeChip(code) }
            }
        }
    }
}

private data class LanguageGroup(
    val variantNames: List<String>,
    val codes: List<String>,
    /** The group's list equals the shown (default) variant's list. */
    val sameAsShown: Boolean,
)

/**
 * The shown variant's group first, then the remaining variants: those
 * sharing the shown list collapse into one "same list" group, the rest group
 * by identical list (the playground's langSheet semantics).
 */
private fun languageGroupsFor(entry: CatalogEntry, shown: CatalogVariant): List<LanguageGroup> {
    val shownCodes = entry.languagesFor(shown)
    if (shownCodes.isEmpty()) return emptyList()
    val groups = mutableListOf(LanguageGroup(listOf(shown.name), shownCodes, sameAsShown = false))
    for (variant in entry.variants) {
        if (variant.name == shown.name) continue
        val codes = entry.languagesFor(variant)
        if (codes.isEmpty()) continue
        val same = codes == shownCodes
        val existing = groups.indexOfFirst { it.sameAsShown == same && it.codes == codes }
        if (existing >= 0) {
            groups[existing] = groups[existing].copy(variantNames = groups[existing].variantNames + variant.name)
        } else {
            groups.add(LanguageGroup(listOf(variant.name), codes, sameAsShown = same))
        }
    }
    return groups
}

/** ISO code in monospace + native language name (the picker's endonym policy). */
@Composable
private fun LanguageCodeChip(code: String) {
    Surface(
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = code,
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                text = LanguageNames.nativeLanguageName(code),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * TASK-1179 AC#3: the benchmark sheet: the card value, the sentence on what
 * each metric measures and where, and the quality-matrix link. A metric row
 * tap opens one detail; the model-card sheet's benchmark row opens both.
 * Unmeasured models keep the sheet (the not-available marker as value).
 */
@Composable
private fun BenchmarkContent(
    entry: CatalogEntry,
    shownVariant: CatalogVariant,
    details: List<BenchmarkDetail>,
) {
    val facts = remember(entry, shownVariant) { ModelCardMetrics.forShownVariant(entry, shownVariant).facts }
    // Round 6: the per-variant comparison lives HERE (Fable's "where bars
    // belong"): the card variant rows carry the plain-language line, the
    // sheet has room for names, staircases and exact numbers. All variants
    // of the family render (the unmeasured sibling outlined + not-available
    // marker, the same honesty as the cards); only multi-variant entries.
    val variantMetrics = remember(entry) {
        entry.variants.map { variant -> variant to ModelCardMetrics.forShownVariant(entry, variant) }
    }
    val context = LocalContext.current
    details.forEach { detail ->
        if (details.size > 1) {
            Text(
                text = stringResource(detail.labelRes),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = stringResource(R.string.metric_sheet_bench_value, detail.valueText(facts)),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (detail == BenchmarkDetail.ACCURACY && facts != null) {
            // Running text wants the UI-locale name ("Russo"), not the
            // picker's endonym ("русский") standing inside a localized sentence.
            Text(
                text = stringResource(
                    R.string.metric_sheet_bench_measured_lang,
                    LanguageNames.displayNameIn(facts.werLanguage, LocalConfiguration.current.locales[0]),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = stringResource(detail.bodyRes),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (variantMetrics.size > 1) {
            // Review round 6: variants sharing the SAME MEASUREMENT for this
            // detail are ONE row (the MetricAwards one-measurement rule;
            // ModelQualityFacts is entry-keyed outside whisper, so Parakeet's
            // SmoothQuant row must not claim its own bench, and the real
            // 3.46 accuracy tie joins turbo+distil). The group key is the
            // DETAIL's value, not the whole facts object (turbo and distil
            // tie on WER but differ in RTF, so they group under Accuracy and
            // split under Speed, exactly like the awards). An all-unmeasured
            // family (gemma/cohere) skips the section entirely: N identical
            // outlined rows are noise.
            val groups = remember(entry, variantMetrics, detail) {
                when (detail) {
                    BenchmarkDetail.ACCURACY -> variantMetrics.groupBy {
                        it.second.facts?.let { f -> f.werPercent to f.werLanguage }
                    }
                    BenchmarkDetail.SPEED -> variantMetrics.groupBy { it.second.facts?.medianRtf }
                }
            }
            if (!(groups.size == 1 && groups.keys.single() == null)) {
                Text(
                    text = stringResource(R.string.metric_sheet_bench_variants),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                groups.forEach { (key, list) ->
                    val facts = list.first().second.facts
                    VariantComparisonRow(
                        title = list.map { (variant, _) ->
                            CatalogVariantUi.of(entry.id, variant.name).titleRes()
                        }.joinToString(),
                        blocks = when (detail) {
                            BenchmarkDetail.ACCURACY ->
                                facts?.let { ModelMetricScale.werBlocks(it.werPercent) } ?: 0
                            BenchmarkDetail.SPEED ->
                                facts?.let { ModelMetricScale.rtfBlocks(it.medianRtf) } ?: 0
                        },
                        unmeasured = key == null,
                        value = detail.valueText(facts),
                    )
                }
            }
        }
    }
    // Round 3 disclosure (Fable's open risk, ship-with-disclosure default):
    // the badges compare only measured models, same bench language.
    Text(
        text = stringResource(R.string.metric_awards_disclosure),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    TextButton(
        onClick = { FeedbackHelper.openUrlOrToast(context, QUALITY_MATRIX_URL) },
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.OpenInNew,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(stringResource(R.string.metric_open_benchmark_table))
    }
}

/**
 * Round 6: one variant-comparison row inside the benchmark sheet: localized
 * variant title (joined names when a group of variants shares one
 * measurement), the shared staircase and the exact value (expert notation
 * is fine here; the sheet is where the numbers live). The unmeasured
 * group renders outlined + the not-available marker, like the cards.
 */
@Composable
private fun VariantComparisonRow(
    title: String,
    blocks: Int,
    unmeasured: Boolean,
    value: String,
) {
    // Review round 6: fixed value width so every row's staircase starts at
    // the same x (intrinsic widths misaligned the bars across rows), with
    // ellipsis at extreme font scales; the merged semantics below carry the
    // full value to TalkBack regardless.
    val rowDescription = "$title: $value"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 32.dp)
            .semantics(mergeDescendants = true) { contentDescription = rowDescription },
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .alignByBaseline(),
        )
        MetricStaircase(
            blocks = blocks,
            unmeasured = unmeasured,
            modifier = Modifier.alignBy { it.measuredHeight },
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .width(72.dp)
                .alignByBaseline(),
        )
    }
}

/**
 * TASK-1179 AC#3: the model-card sheet. The HuggingFace row derives its URL
 * from the shown variant's source.repo ([HfUrls.browseUrl] handles the
 * subpath repos); the two rows below mirror the metric rows' taps.
 */
@Composable
private fun CardContent(
    entry: CatalogEntry,
    shownVariant: CatalogVariant,
    onOpenSheet: (ModelMetricSheet) -> Unit,
) {
    val languageCount = entry.languagesFor(shownVariant).size
    val context = LocalContext.current
    val repo = shownVariant.source.repo
    if (repo != null) {
        SheetListRow(
            icon = Icons.AutoMirrored.Filled.OpenInNew,
            title = stringResource(R.string.metric_sheet_hf_link),
            subtitle = repo,
            onClick = { FeedbackHelper.openUrlOrToast(context, HfUrls.browseUrl(repo)) },
        )
    }
    SheetListRow(
        icon = Icons.Default.Translate,
        title = stringResource(R.string.metric_sheet_languages_title),
        subtitle = pluralStringResource(
            R.plurals.model_info_languages_count,
            languageCount,
            languageCount,
        ),
        onClick = { onOpenSheet(ModelMetricSheet.Languages) },
        trailing = { ChevronIcon() },
    )
    SheetListRow(
        icon = Icons.Default.BarChart,
        title = stringResource(R.string.metric_sheet_bench_title),
        subtitle = stringResource(R.string.metric_sheet_bench_subtitle),
        onClick = {
            onOpenSheet(
                ModelMetricSheet.Benchmark(listOf(BenchmarkDetail.ACCURACY, BenchmarkDetail.SPEED)))
        },
        trailing = { ChevronIcon() },
    )
}

@Composable
private fun ChevronIcon() {
    Icon(
        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(20.dp),
    )
}

@Composable
private fun SheetListRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        trailing?.invoke()
    }
}
