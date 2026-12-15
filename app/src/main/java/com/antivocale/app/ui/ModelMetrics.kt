package com.antivocale.app.ui

import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.catalog.CatalogEntry
import com.antivocale.app.data.catalog.CatalogVariant

/**
 * TASK-1179: the 5-block scale behind the Models tab metric cards. The
 * comparison block itself was removed in TASK-1197; the scale still feeds the
 * surviving card lane (the per-variant speed-level word via [rtfBlocks] and
 * [wordAccuracyPercent], the award competition, the placement tuples).
 *
 * Every metric maps to 1..5 blocks with MORE BLOCKS ALWAYS MEANING BETTER
 * (WER and RTF are inverted by their thresholds, size by MB bands). The
 * thresholds are the calibrated bands from the maintainer-approved
 * playground (/tmp/av-model-cards-playground.html, its SCALE_TABLE is the
 * single source this object ports), not linear interpolation: the bands
 * spread the models the catalog actually ships across the 5 levels instead
 * of crowding them into one block.
 *
 * Pure Kotlin, no Android imports, so every band edge is JVM-testable
 * (AudioDurationPolicy pattern).
 */
object ModelMetricScale {

    /** WER % bands: [0,5]=5, (5,8]=4, (8,12]=3, (12,20]=2, >20=1. */
    fun werBlocks(werPercent: Double): Int = when {
        werPercent <= 5.0 -> 5
        werPercent <= 8.0 -> 4
        werPercent <= 12.0 -> 3
        werPercent <= 20.0 -> 2
        else -> 1
    }

    /** Median RTF bands: [0,0.06]=5, (0.06,0.15]=4, (0.15,0.3]=3, (0.3,0.6]=2, >0.6=1. */
    fun rtfBlocks(rtf: Double): Int = when {
        rtf <= 0.06 -> 5
        rtf <= 0.15 -> 4
        rtf <= 0.3 -> 3
        rtf <= 0.6 -> 2
        else -> 1
    }

    /** Download size bands (MB, inverted: smaller = more blocks): [0,100]=5, (100,500]=4, (500,1000]=3, (1000,2000]=2, >2000=1. */
    fun compactnessBlocks(sizeMb: Long): Int = when {
        sizeMb <= 100 -> 5
        sizeMb <= 500 -> 4
        sizeMb <= 1000 -> 3
        sizeMb <= 2000 -> 2
        else -> 1
    }

    /** Language count bands: 1=1, 2-5=2, 6-15=3, 16-50=4, 51+=5. */
    fun languageBlocks(languageCount: Int): Int = when {
        languageCount <= 1 -> 1
        languageCount <= 5 -> 2
        languageCount <= 15 -> 3
        languageCount <= 50 -> 4
        else -> 5
    }

    /**
     * Round 5: the variant line's WORD accuracy (100 minus WER):
     * higher-is-better with no glossary. The exact WER stays in the
     * benchmark sheet; this is the plain-language twin, pinned in tests
     * against a sign error.
     */
    fun wordAccuracyPercent(werPercent: Double): Double = 100.0 - werPercent
}

/**
 * The measured quality facts one (entry, variant) pair carries. A model the
 * harness has not measured has NO facts (null), which the card renders with
 * the not-available marker and zero blocks: never a fabricated or rescaled
 * number.
 *
 * PROVENANCE (update together with docs/quality-matrix.md when the matrix
 * re-runs; ModelMetricsTest cross-pins the constants against the generated
 * page): eval/results/quality-matrix-2026-11-01.json, harness
 * `eval/fleurs_bench.py` at commit 424fcb43, sherpa-onnx 2.0.1, Apple M3
 * Pro, 40 FLEURS clips per (model, language) cell. [werPercent] is the
 * matrix's Italian WER for the model (the app's reference bench language);
 * [medianRtf] is the median RTF across that model's measured languages,
 * the number the docs page itself quotes. GigaAM's row is the v3
 * predecessor's Russian measurement (the docs winners table carries it on
 * the v4 row; v4 was validated for clean decode, not re-benched).
 *
 * Keyed per variant where the harness measured variants separately (the
 * Whisper family) and per entry otherwise; unlisted pairs are unmeasured.
 */
data class ModelQualityFacts(
    val werPercent: Double,
    val medianRtf: Double,
    /** ISO code of the language [werPercent] was measured on. */
    val werLanguage: String,
) {
    companion object {

        private val variantFacts: Map<String, ModelQualityFacts> = mapOf(
            "whisper/turbo" to ModelQualityFacts(werPercent = 3.46, medianRtf = 0.417, werLanguage = "it"),
            "whisper/small" to ModelQualityFacts(werPercent = 8.00, medianRtf = 0.283, werLanguage = "it"),
            "whisper/distil-large-v3-it" to ModelQualityFacts(werPercent = 3.46, medianRtf = 0.183, werLanguage = "it"),
        )

        private val entryFacts: Map<String, ModelQualityFacts> = mapOf(
            // parakeet-stock-int8 measurement; stock-int8 is the entry's default variant.
            "sherpa-onnx" to ModelQualityFacts(werPercent = 3.95, medianRtf = 0.049, werLanguage = "it"),
            // v3 measurement on Russian (see class KDoc); v4 is the default variant.
            "gigaam" to ModelQualityFacts(werPercent = 5.52, medianRtf = 0.036, werLanguage = "ru"),
        )

        /**
         * The facts for one variant: a variant-specific measurement wins over
         * the entry-level one; null when neither exists (unmeasured).
         */
        fun forVariant(entryId: String, variantName: String): ModelQualityFacts? =
            variantFacts["$entryId/$variantName"] ?: entryFacts[entryId]
    }
}

/**
 * The metric numbers one (entry, variant) pair shows on the Models tab. All
 * describe the SAME variant, so a badge can never contradict a number
 * rendered next to it; the variant rows carry their own sizes and language
 * counts.
 */
data class ModelCardMetrics(
    val entryId: String,
    val variantName: String,
    val facts: ModelQualityFacts?,
    val sizeMb: Long,
    val languageCount: Int,
) {
    /** False when no harness measurement exists for this variant. */
    val measured: Boolean get() = facts != null

    /** The award-competition identity of this (entry, variant) pair. */
    val key: VariantKey get() = VariantKey(entryId, variantName)

    // The band properties are pinned JVM surface since TASK-1179; after the
    // TASK-1197 block removal only rtfBlocks has a production consumer (the
    // per-variant speed-level word), the rest are kept with their tests.
    val werBlocks: Int get() = facts?.let { ModelMetricScale.werBlocks(it.werPercent) } ?: 0
    val rtfBlocks: Int get() = facts?.let { ModelMetricScale.rtfBlocks(it.medianRtf) } ?: 0
    val compactnessBlocks: Int get() = ModelMetricScale.compactnessBlocks(sizeMb)
    val languageBlocks: Int get() = ModelMetricScale.languageBlocks(languageCount)

    companion object {
        /**
         * The default-variant form: the stable, catalog-wide statement of
         * what the family offers. Pinned in ModelMetricsTest; production
         * sites resolve the SHOWN variant through [forShownVariant].
         */
        fun forEntry(entry: CatalogEntry): ModelCardMetrics =
            forShownVariant(entry, entry.defaultVariant)

        /**
         * The card describes the variant it SHOWS.
         * The main tab shows a family (the default variant decides, stable
         * across the language/device-fit filters, which only hide variant
         * rows); a curated per-language card renders ONE variant and must
         * describe THAT one (review round 1: the Italian curated Whisper
         * card would otherwise show small's numbers and link small's repo
         * under the distil-IT card). Sizes come from the catalog's
         * estimatedSizeMB and language counts from the policy-coherent
         * resolution (entry.languagesFor, the same derivation the Settings
         * picker and CatalogVariantUi use).
         */
        fun forShownVariant(entry: CatalogEntry, variant: CatalogVariant): ModelCardMetrics =
            ModelCardMetrics(
                entryId = entry.id,
                variantName = variant.name,
                facts = ModelQualityFacts.forVariant(entry.id, variant.name),
                sizeMb = variant.estimatedSizeMB,
                languageCount = entry.languagesFor(variant).size,
            )
    }
}

/** The category badges one VARIANT can carry (TASK-1179 AC#4, round 3). */
enum class MetricAward { SPEED, ACCURACY, COMPACTNESS, MULTILINGUAL }

/** One (entry, variant) pair: the identity awards are computed on. */
data class VariantKey(val entryId: String, val variantName: String)

/**
 * TASK-1179 round 3: a PURE FUNCTION of the shown variants' metric tuples
 * (facts + size + language count), JVM-pinned. Since TASK-1197 removed the
 * header comparison block, the remaining consumer is the per-variant metric
 * line (the award chips render wherever a variant carries an award):
 *  - [SINGLE_VARIANT]: one shown variant (or a curated single-variant card).
 *  - [IDENTICAL_TUPLES]: several shown variants whose tuples are all equal
 *    (cohere: 14 x 431 MB, unmeasured, 1 language): no per-variant line
 *    (14 identical lines are noise).
 *  - [PER_VARIANT]: several variants with differing tuples: each variant
 *    row carries its own metric line.
 */
enum class VariantMetricPlacement { SINGLE_VARIANT, IDENTICAL_TUPLES, PER_VARIANT }

fun variantMetricPlacement(shown: List<ModelCardMetrics>): VariantMetricPlacement = when {
    shown.size <= 1 -> VariantMetricPlacement.SINGLE_VARIANT
    shown.map { Triple(it.facts, it.sizeMb, it.languageCount) }.distinct().size == 1 ->
        VariantMetricPlacement.IDENTICAL_TUPLES
    else -> VariantMetricPlacement.PER_VARIANT
}

/** The entry-level convenience: placement over the SHOWN catalog variants. */
fun variantMetricPlacementFor(entry: CatalogEntry, shown: List<CatalogVariant>): VariantMetricPlacement =
    variantMetricPlacement(shown.map { ModelCardMetrics.forShownVariant(entry, it) })

/**
 * Badge assignment over the REAL catalog, per VARIANT (round 3; the entry
 * default no longer mediates). SPEED competes across every measured
 * variant; ACCURACY competes only among variants measured on the SAME bench
 * language and only when that language has at least two measured
 * competitors (today: Italian, where the 3.46 tie is REAL and the badge is
 * shared by whisper turbo and distil-IT; Russian has no competitor, so
 * GigaAM carries no accuracy badge); COMPACTNESS and MULTILINGUAL are
 * catalog facts and compete across all variants. Ties all win; unmeasured
 * variants never win a measurement badge.
 */
object MetricAwards {

    // The winners are catalog-global, but the lookup runs per rendered
    // card/variant; memoize on the entries list identity (BundledCatalog
    // caches it per process; a test re-seed swaps the instance and
    // invalidates), one slot per visibility set like round 2.
    @Volatile
    private var cache: Pair<List<CatalogEntry>, Map<VariantKey, Set<MetricAward>>>? = null

    @Volatile
    private var visibleCache:
        Triple<List<CatalogEntry>, Set<String>, Map<VariantKey, Set<MetricAward>>>? = null

    /**
     * [visibleIds] mirrors the render filters that hide an entry on a whole
     * BUILD (whistle on stub builds, Cohere without the runner binary): a
     * badge is only awarded to a variant the user can see. Null = every
     * entry visible (the memoized default form).
     */
    fun variantWinners(visibleIds: Set<String>? = null): Map<VariantKey, Set<MetricAward>> {
        val entries = BundledCatalog.entries()
        if (visibleIds == null) {
            cache?.let { (key, value) -> if (key === entries) return value }
        } else {
            visibleCache?.let { (key, vis, value) ->
                if (key === entries && vis == visibleIds) return value
            }
        }
        val variants = entries
            .filter { visibleIds == null || it.id in visibleIds }
            .flatMap { e -> e.variants.map { ModelCardMetrics.forShownVariant(e, it) } }
        val defaultVariantNames = entries.associate { e -> e.id to e.defaultVariant.name }

        fun award(
            target: MutableMap<VariantKey, MutableSet<MetricAward>>,
            metric: MetricAward,
            candidates: List<ModelCardMetrics>,
            selector: (ModelCardMetrics) -> Double,
        ) {
            if (candidates.isEmpty()) return
            val best = candidates.minOf(selector)
            candidates.filter { selector(it) == best }
                .groupBy { it.entryId }
                .forEach { (entryId, group) ->
                    // Variants of one entry sharing IDENTICAL facts are ONE
                    // measurement (gigaam v3/v4 both inherit the entry's v3
                    // numbers): the badge lands on the entry's default
                    // variant, never duplicated across the family. Variants
                    // with DIFFERENT facts that tie on the selector (whisper
                    // turbo and distil-IT, both 3.46 Italian) are distinct
                    // measurements and all win.
                    val holders =
                        if (group.size > 1 && group.map { it.facts }.distinct().size == 1) {
                            listOfNotNull(
                                group.firstOrNull { it.variantName == defaultVariantNames[entryId] }
                                    ?: group.first())
                        } else {
                            group
                        }
                    holders.forEach { m ->
                        target.getOrPut(m.key) { mutableSetOf() }.add(metric)
                    }
                }
        }

        val result = mutableMapOf<VariantKey, MutableSet<MetricAward>>()
        award(result, MetricAward.SPEED, variants.filter { it.measured }) { it.facts!!.medianRtf }
        // Accuracy: per bench language, only where the language has a real
        // contest (two DISTINCT WER values; one shared measurement inherited
        // by several variants of one entry is not a contest).
        variants.filter { it.measured }
            .groupBy { it.facts!!.werLanguage }
            .filterValues { grouped -> grouped.map { it.facts!!.werPercent }.distinct().size >= 2 }
            .forEach { (_, grouped) ->
                award(result, MetricAward.ACCURACY, grouped) { it.facts!!.werPercent }
            }
        // The selector is minimized, so the raw size picks the smallest
        // download and the negated count picks the most languages.
        award(result, MetricAward.COMPACTNESS, variants) { it.sizeMb.toDouble() }
        award(result, MetricAward.MULTILINGUAL, variants) { -it.languageCount.toDouble() }

        val frozen = result.mapValues { (_, v) -> v.toSet() }
        if (visibleIds == null) cache = entries to frozen
        else visibleCache = Triple(entries, visibleIds, frozen)
        return frozen
    }

    fun forVariant(
        entryId: String,
        variantName: String,
        visibleIds: Set<String>? = null,
    ): Set<MetricAward> =
        variantWinners(visibleIds)[VariantKey(entryId, variantName)] ?: emptySet()
}
