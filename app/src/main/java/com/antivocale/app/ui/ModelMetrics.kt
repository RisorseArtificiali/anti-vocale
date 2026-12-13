package com.antivocale.app.ui

import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.catalog.CatalogEntry
import com.antivocale.app.data.catalog.CatalogVariant

/**
 * TASK-1179: the 5-block scale behind the Models tab metric comparison block.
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
 * The four numbers the metric block on one entry card shows. All describe the
 * SAME variant (the entry's default), so a badge can never contradict a
 * number rendered next to it; the variant rows below the block carry their
 * own sizes and language counts as before.
 */
data class ModelCardMetrics(
    val entryId: String,
    val variantName: String,
    val facts: ModelQualityFacts?,
    val sizeMb: Long,
    val languageCount: Int,
) {
    /** False = the outlined-segment treatment (unmeasured metrics render border-only blocks). */
    val measured: Boolean get() = facts != null

    val werBlocks: Int get() = facts?.let { ModelMetricScale.werBlocks(it.werPercent) } ?: 0
    val rtfBlocks: Int get() = facts?.let { ModelMetricScale.rtfBlocks(it.medianRtf) } ?: 0
    val compactnessBlocks: Int get() = ModelMetricScale.compactnessBlocks(sizeMb)
    val languageBlocks: Int get() = ModelMetricScale.languageBlocks(languageCount)

    companion object {
        /**
         * The default-variant form [MetricAwards] competes on (the stable,
         * catalog-wide statement of what the family offers).
         */
        fun forEntry(entry: CatalogEntry): ModelCardMetrics =
            forShownVariant(entry, entry.defaultVariant)

        /**
         * The block's display rule: the card describes the variant it SHOWS.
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

/** The category badges one card can carry (TASK-1179 AC#4). */
enum class MetricAward { SPEED, ACCURACY, COMPACTNESS, MULTILINGUAL }

/**
 * Badge assignment over the REAL catalog: for each category, every entry
 * whose DISPLAYED metric (its default variant's, exactly what the block
 * shows) is the best among the entries that have the value wins the badge.
 * Velocita and Accuratezza compare only measured entries (an N/D card never
 * wins a measurement badge); Compattezza and Multilingua compare every
 * entry (catalog facts, always present). Ties would all win; on the shipped
 * catalog each category has exactly one winner (pinned by test).
 */
object MetricAwards {

    // The winners are catalog-global, but the lookup runs per rendered card;
    // memoize on the entries list identity (BundledCatalog caches it per
    // process; a test re-seed swaps the instance and invalidates).
    @Volatile
    private var cache: Pair<List<CatalogEntry>, Map<MetricAward, Set<String>>>? = null

    // The build-visibility form: production ALWAYS passes a non-null set,
    // so it gets its own slot keyed on the set's content (the build-level
    // set is stable per process), or the documented cache would be dead.
    @Volatile
    private var visibleCache: Triple<List<CatalogEntry>, Set<String>, Map<MetricAward, Set<String>>>? = null

    /**
     * [visibleIds] mirrors the render filters that hide an entry on a whole
     * BUILD (whistle on stub builds, Cohere without the runner binary): a
     * badge is only awarded to a card the user can see, or the category
     * would silently lose its winner. Null = every entry visible.
     */
    fun winners(visibleIds: Set<String>? = null): Map<MetricAward, Set<String>> {
        val entries = BundledCatalog.entries()
        if (visibleIds == null) {
            cache?.let { (key, value) -> if (key === entries) return value }
        } else {
            visibleCache?.let { (key, vis, value) -> if (key === entries && vis == visibleIds) return value }
        }
        val metrics = entries
            .filter { visibleIds == null || it.id in visibleIds }
            .associate { it.id to ModelCardMetrics.forEntry(it) }
        fun best(compare: (ModelCardMetrics) -> Double?): Set<String> {
            val candidates = metrics.values.mapNotNull { m -> compare(m)?.let { m to it } }
            if (candidates.isEmpty()) return emptySet()
            val bestValue = candidates.minOf { it.second }
            return candidates.filter { it.second == bestValue }.map { it.first.entryId }.toSet()
        }
        return mapOf(
            MetricAward.SPEED to best { it.facts?.medianRtf },
            MetricAward.ACCURACY to best { it.facts?.werPercent },
            // The selector is minimized, so the raw size picks the smallest
            // download and the negated count picks the most languages.
            MetricAward.COMPACTNESS to best { it.sizeMb.toDouble() },
            MetricAward.MULTILINGUAL to best { -it.languageCount.toDouble() },
        ).also {
            if (visibleIds == null) cache = entries to it
            else visibleCache = Triple(entries, visibleIds, it)
        }
    }

    fun forEntry(entryId: String, visibleIds: Set<String>? = null): Set<MetricAward> =
        winners(visibleIds).filterValues { entryId in it }.keys
}
