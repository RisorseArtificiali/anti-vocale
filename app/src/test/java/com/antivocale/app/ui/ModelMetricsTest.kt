package com.antivocale.app.ui

import com.antivocale.app.R
import com.antivocale.app.transcription.CatalogVariantUi
import com.antivocale.app.transcription.bundledCatalogEntriesForTest
import com.antivocale.app.transcription.seedCatalogForTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * TASK-1179: the model-card metric pure core. Pins the 5-block scale
 * band edges exactly (the AC's calibrated thresholds), the default-variant
 * display rule, the measured-facts provenance, the catalog-derived language
 * counts (Qwen3 59 not 8, Whistle 7 not 100+), and the badge uniqueness on
 * the real catalog (one winner per category). TASK-1197 removed the
 * comparison block and its sheets; these functions still feed the surviving
 * card lane (the per-variant line, the award chips, the placement).
 */
class ModelMetricsTest {

    @Before
    fun seedCatalog() {
        // MetricAwards reads the BundledCatalog singleton; the pure probes
        // below also cross-check against the same seeded entries.
        seedCatalogForTest()
    }

    // ==================== scale band edges (AC#2) ====================

    @Test
    fun `wer band edges`() {
        assertEquals(5, ModelMetricScale.werBlocks(0.0))
        assertEquals(5, ModelMetricScale.werBlocks(5.0))
        assertEquals(4, ModelMetricScale.werBlocks(5.01))
        assertEquals(4, ModelMetricScale.werBlocks(8.0))
        assertEquals(3, ModelMetricScale.werBlocks(8.01))
        assertEquals(3, ModelMetricScale.werBlocks(12.0))
        assertEquals(2, ModelMetricScale.werBlocks(12.01))
        assertEquals(2, ModelMetricScale.werBlocks(20.0))
        assertEquals(1, ModelMetricScale.werBlocks(20.01))
        assertEquals(1, ModelMetricScale.werBlocks(99.0))
    }

    @Test
    fun `rtf band edges`() {
        assertEquals(5, ModelMetricScale.rtfBlocks(0.0))
        assertEquals(5, ModelMetricScale.rtfBlocks(0.06))
        assertEquals(4, ModelMetricScale.rtfBlocks(0.061))
        assertEquals(4, ModelMetricScale.rtfBlocks(0.15))
        assertEquals(3, ModelMetricScale.rtfBlocks(0.151))
        assertEquals(3, ModelMetricScale.rtfBlocks(0.3))
        assertEquals(2, ModelMetricScale.rtfBlocks(0.301))
        assertEquals(2, ModelMetricScale.rtfBlocks(0.6))
        assertEquals(1, ModelMetricScale.rtfBlocks(0.61))
    }

    @Test
    fun `compactness band edges in MB`() {
        assertEquals(5, ModelMetricScale.compactnessBlocks(0))
        assertEquals(5, ModelMetricScale.compactnessBlocks(100))
        assertEquals(4, ModelMetricScale.compactnessBlocks(101))
        assertEquals(4, ModelMetricScale.compactnessBlocks(500))
        assertEquals(3, ModelMetricScale.compactnessBlocks(501))
        assertEquals(3, ModelMetricScale.compactnessBlocks(1000))
        assertEquals(2, ModelMetricScale.compactnessBlocks(1001))
        assertEquals(2, ModelMetricScale.compactnessBlocks(2000))
        assertEquals(1, ModelMetricScale.compactnessBlocks(2001))
    }

    @Test
    fun `language band edges`() {
        assertEquals(1, ModelMetricScale.languageBlocks(1))
        assertEquals(2, ModelMetricScale.languageBlocks(2))
        assertEquals(2, ModelMetricScale.languageBlocks(5))
        assertEquals(3, ModelMetricScale.languageBlocks(6))
        assertEquals(3, ModelMetricScale.languageBlocks(15))
        assertEquals(4, ModelMetricScale.languageBlocks(16))
        assertEquals(4, ModelMetricScale.languageBlocks(50))
        assertEquals(5, ModelMetricScale.languageBlocks(51))
        assertEquals(5, ModelMetricScale.languageBlocks(105))
    }

    /** AC#2's direction clause: more blocks must always mean better, at every band. */
    @Test
    fun `every scale is monotone in the better direction`() {
        // WER: lower is better.
        listOf(4.0, 6.0, 9.0, 15.0, 30.0).zipWithNext().forEach { (better, worse) ->
            assertTrue(
                "WER $better must score at least WER $worse",
                ModelMetricScale.werBlocks(better) >= ModelMetricScale.werBlocks(worse),
            )
        }
        // RTF: lower is better.
        listOf(0.05, 0.10, 0.20, 0.45, 0.9).zipWithNext().forEach { (better, worse) ->
            assertTrue(ModelMetricScale.rtfBlocks(better) >= ModelMetricScale.rtfBlocks(worse))
        }
        // Size: smaller is better.
        listOf(50L, 200L, 700L, 1500L, 3000L).zipWithNext().forEach { (better, worse) ->
            assertTrue(ModelMetricScale.compactnessBlocks(better) >= ModelMetricScale.compactnessBlocks(worse))
        }
        // Languages: more is better.
        listOf(1, 3, 10, 30, 60).zipWithNext().forEach { (worse, better) ->
            assertTrue(ModelMetricScale.languageBlocks(better) >= ModelMetricScale.languageBlocks(worse))
        }
    }

    // ==================== measured facts (AC#5) ====================

    @Test
    fun `measured facts carry the quality-matrix values`() {
        // docs/quality-matrix.md, Italian row + the harness median RTFs.
        val parakeet = ModelQualityFacts.forVariant("sherpa-onnx", "stock-int8")!!
        assertEquals(3.95, parakeet.werPercent, 1e-9)
        assertEquals(0.049, parakeet.medianRtf, 1e-9)
        val small = ModelQualityFacts.forVariant("whisper", "small")!!
        assertEquals(8.00, small.werPercent, 1e-9)
        assertEquals(0.283, small.medianRtf, 1e-9)
        val turbo = ModelQualityFacts.forVariant("whisper", "turbo")!!
        assertEquals(3.46, turbo.werPercent, 1e-9)
        val gigaam = ModelQualityFacts.forVariant("gigaam", "v4")!!
        assertEquals(5.52, gigaam.werPercent, 1e-9)
        assertEquals("ru", gigaam.werLanguage)
    }

    @Test
    fun `unmeasured models have no facts, never invented ones`() {
        assertNull(ModelQualityFacts.forVariant("whisper", "medium"))
        assertNull(ModelQualityFacts.forVariant("qwen3-asr", "0.6b-int4"))
        assertNull(ModelQualityFacts.forVariant("nemotron-streaming", "1120ms-int8"))
        assertNull(ModelQualityFacts.forVariant("whistle", "v1"))
        assertNull(ModelQualityFacts.forVariant("cohere-transcribe", "nano-it"))
        assertNull(ModelQualityFacts.forVariant("llm", "gemma-4-e2b"))
    }

    @Test
    fun `the card metrics describe the default variant and render unmeasured as zero blocks`() {
        val entries = bundledCatalogEntriesForTest().associateBy { it.id }
        val parakeet = ModelCardMetrics.forEntry(entries.getValue("sherpa-onnx"))
        assertEquals("stock-int8", parakeet.variantName)
        assertTrue("measured entries fill their blocks", parakeet.measured)
        assertEquals(640, parakeet.sizeMb)
        assertEquals(25, parakeet.languageCount)
        assertEquals(5, parakeet.werBlocks) // 3.95 -> band [0,5]
        assertEquals(5, parakeet.rtfBlocks) // 0.049 -> band [0,0.06]
        assertEquals(3, parakeet.compactnessBlocks) // 640MB -> (500,1000]
        assertEquals(4, parakeet.languageBlocks) // 25 -> 16-50

        val whisper = ModelCardMetrics.forEntry(entries.getValue("whisper"))
        assertEquals("small", whisper.variantName)
        assertEquals(8.00, whisper.facts!!.werPercent, 1e-9)

        val qwen3 = ModelCardMetrics.forEntry(entries.getValue("qwen3-asr"))
        assertNull(qwen3.facts)
        // Unmeasured metrics render OUTLINED segments with no tap (the
        // composable keys on this flag): zero filled blocks must never read
        // as "worst" when the truth is "not measured".
        assertEquals(false, qwen3.measured)
        assertTrue("the unmeasured speed row also renders outlined", !qwen3.measured)
        assertEquals(0, qwen3.werBlocks)
        assertEquals(0, qwen3.rtfBlocks)
        // Size and languages are catalog facts: present even when unmeasured.
        assertEquals(606, qwen3.sizeMb)
        assertEquals(3, qwen3.compactnessBlocks)
    }

    @Test
    fun `a curated card describes its single shown variant not the default`() {
        // Review round 1: the Italian curated whisper card renders only
        // distil-large-v3-it; the block must not show small's numbers.
        val entries = bundledCatalogEntriesForTest().associateBy { it.id }
        val whisper = entries.getValue("whisper")
        val distil = ModelCardMetrics.forShownVariant(whisper, whisper.variant("distil-large-v3-it")!!)
        assertEquals("distil-large-v3-it", distil.variantName)
        assertEquals(3.46, distil.facts!!.werPercent, 1e-9)
        assertEquals(0.183, distil.facts!!.medianRtf, 1e-9)
        assertEquals(984, distil.sizeMb)
        assertEquals(1, distil.languageCount)
        // ...while the family card (no filter) describes the default: small.
        assertEquals("small", ModelCardMetrics.forEntry(whisper).variantName)
    }

    // ==================== catalog-derived language counts (AC#5) ====================

    @Test
    fun `qwen3 counts 59 languages and whistle 7 through the policy-coherent resolution`() {
        assertEquals(59, CatalogVariantUi.of("qwen3-asr").supportedLanguageCodes.size)
        assertEquals(7, CatalogVariantUi.of("whistle").supportedLanguageCodes.size)
        // The card metrics derive from the same resolution.
        val entries = bundledCatalogEntriesForTest().associateBy { it.id }
        assertEquals(59, ModelCardMetrics.forEntry(entries.getValue("qwen3-asr")).languageCount)
        assertEquals(7, ModelCardMetrics.forEntry(entries.getValue("whistle")).languageCount)
    }

    // ==================== badge assignment (AC#4, round 3: per variant) ====================

    @Test
    fun `variant winners on the real catalog - speed compactness languages single, accuracy shared`() {
        val winners = MetricAwards.variantWinners()
        fun holders(award: MetricAward) = winners.filterValues { award in it }.keys
        assertEquals(
            setOf(VariantKey("gigaam", "v4")),
            holders(MetricAward.SPEED),
        )
        // The Italian bench has a REAL tie (lead-confirmed against the
        // matrix JSON): turbo and distil-IT both 3.46, shared badge;
        // sherpa stock-int8 3.95 loses; Russian has no competitor, so
        // gigaam carries no accuracy badge at all.
        assertEquals(
            setOf(
                VariantKey("whisper", "turbo"),
                VariantKey("whisper", "distil-large-v3-it"),
            ),
            holders(MetricAward.ACCURACY),
        )
        assertEquals(setOf(VariantKey("whistle", "v1")), holders(MetricAward.COMPACTNESS))
        assertEquals(setOf(VariantKey("llm", "gemma-4-e2b")), holders(MetricAward.MULTILINGUAL))
    }

    @Test
    fun `an unmeasured variant never wins a measurement badge`() {
        val winners = MetricAwards.variantWinners()
        assertTrue(VariantKey("qwen3-asr", "0.6b-int4") !in winners)
        assertTrue(VariantKey("nemotron-streaming", "1120ms-int8") !in winners)
        assertTrue(VariantKey("whisper", "medium") !in winners)
    }

    @Test
    fun `forVariant resolves per variant, not per entry`() {
        assertEquals(
            setOf(MetricAward.ACCURACY),
            MetricAwards.forVariant("whisper", "distil-large-v3-it"),
        )
        assertEquals(
            setOf(MetricAward.ACCURACY),
            MetricAwards.forVariant("whisper", "turbo"),
        )
        // small is measured on Italian but loses; medium is unmeasured.
        assertEquals(emptySet<MetricAward>(), MetricAwards.forVariant("whisper", "small"))
        assertEquals(emptySet<MetricAward>(), MetricAwards.forVariant("whisper", "medium"))
        assertEquals(setOf(MetricAward.SPEED), MetricAwards.forVariant("gigaam", "v4"))
        // v3 shares the entry's Russian measurement but has no competitor either.
        assertEquals(emptySet<MetricAward>(), MetricAwards.forVariant("gigaam", "v3"))
    }

    @Test
    fun `a build-hidden entry cannot win a badge the visible cards cannot show`() {
        // The stub-whistle build: whistle is filtered from the tab, so the
        // compactness badge moves to the smallest VISIBLE download (TASK-1409
        // B1: the 38-pack catalog's smallest tinyasr pack, en-fa's 35 MB,
        // ahead of gigaam v4's 248 MB) instead of silently vanishing.
        val visible = bundledCatalogEntriesForTest().map { it.id }.filter { it != "whistle" }.toSet()
        val winners = MetricAwards.variantWinners(visible)
        assertEquals(
            setOf(VariantKey("tinyasr", "en-fa")),
            winners.filterValues { MetricAward.COMPACTNESS in it }.keys,
        )
    }

    // ==================== round 3 placement (pure function of shown variants) ====================

    @Test
    fun `placement pins on the real catalog`() {
        val entries = bundledCatalogEntriesForTest().associateBy { it.id }
        fun placementOf(entryId: String): VariantMetricPlacement =
            variantMetricPlacementFor(entries.getValue(entryId), entries.getValue(entryId).variants)
        // Single-variant entries: the full header block.
        assertEquals(VariantMetricPlacement.SINGLE_VARIANT, placementOf("qwen3-asr"))
        assertEquals(VariantMetricPlacement.SINGLE_VARIANT, placementOf("nemotron-streaming"))
        assertEquals(VariantMetricPlacement.SINGLE_VARIANT, placementOf("whistle"))
        // Differing tuples: header keeps languages only, strips per variant.
        assertEquals(VariantMetricPlacement.PER_VARIANT, placementOf("whisper"))
        assertEquals(VariantMetricPlacement.PER_VARIANT, placementOf("sherpa-onnx"))
        assertEquals(VariantMetricPlacement.PER_VARIANT, placementOf("gigaam"))
        assertEquals(VariantMetricPlacement.PER_VARIANT, placementOf("llm"))
        // Identical tuples (cohere: 14 x 431 MB, unmeasured, 1 language):
        // one full header, no per-variant strips.
        assertEquals(VariantMetricPlacement.IDENTICAL_TUPLES, placementOf("cohere-transcribe"))
    }

    @Test
    fun `a curated single shown variant is SINGLE_VARIANT even in a multi-variant entry`() {
        val whisper = bundledCatalogEntriesForTest().first { it.id == "whisper" }
        val shown = listOf(whisper.variant("distil-large-v3-it")!!)
        assertEquals(VariantMetricPlacement.SINGLE_VARIANT, variantMetricPlacementFor(whisper, shown))
    }

    @Test
    fun `sherpa-onnx lands PER_VARIANT on the size axis alone`() {
        // Both parakeet variants share the entry's measured facts and
        // language count; only the download size differs, and that is
        // enough to draw per-variant strips.
        val sherpa = bundledCatalogEntriesForTest().first { it.id == "sherpa-onnx" }
        val tuples = sherpa.variants.map { ModelCardMetrics.forShownVariant(sherpa, it) }
        assertEquals(2, tuples.map { Triple(it.facts, it.sizeMb, it.languageCount) }.distinct().size)
        assertEquals(VariantMetricPlacement.PER_VARIANT, variantMetricPlacement(tuples))
    }

    /**
     * Review round 1 (the repo's claim-pin convention): the Kotlin constants
     * must match the GENERATED quality-matrix page, so a matrix re-run that
     * changes a number fails here instead of leaving stale card numbers.
     * WERs and the two documented RTFs come from the page; the small/turbo
     * median RTFs live only in the dated JSON (see the provenance KDoc).
     */
    @Test
    fun `the measured constants match the generated quality-matrix page`() {
        val page = com.antivocale.app.testing.RepoFiles.readText("../docs/quality-matrix.md")
        val italianLine = Regex("Italian, every measured model \\(WER\\): (.*?)(?=\\n<!--|\\n\\n)")
            .find(page)?.groupValues?.get(1)
            ?: throw AssertionError("the Italian per-model WER line is missing from docs/quality-matrix.md")
        fun documented(model: String): Double =
            Regex("$model ([0-9]+(?:\\.[0-9]+)?)").find(italianLine)?.groupValues?.get(1)?.toDouble()
                ?: throw AssertionError("no WER for $model in: $italianLine")
        assertEquals(documented("Parakeet TDT"), ModelQualityFacts.forVariant("sherpa-onnx", "stock-int8")!!.werPercent, 1e-9)
        assertEquals(documented("Whisper Distil Italian"), ModelQualityFacts.forVariant("whisper", "distil-large-v3-it")!!.werPercent, 1e-9)
        assertEquals(documented("Whisper Small"), ModelQualityFacts.forVariant("whisper", "small")!!.werPercent, 1e-9)
        assertEquals(documented("Whisper Turbo"), ModelQualityFacts.forVariant("whisper", "turbo")!!.werPercent, 1e-9)
        // The winners table's Russian row carries the GigaAM figure.
        val russian = Regex("\\| Russian \\| GigaAM v4 \\| ([0-9.]+)").find(page)
            ?: throw AssertionError("the GigaAM Russian row is missing from docs/quality-matrix.md")
        assertEquals(russian.groupValues[1].toDouble(), ModelQualityFacts.forVariant("gigaam", "v4")!!.werPercent, 1e-9)
        // The speed line's two rounded medians.
        assertTrue(
            "Parakeet median RTF must round to the documented 0.05",
            String.format(java.util.Locale.ROOT, "%.2f", ModelQualityFacts.forVariant("sherpa-onnx", "stock-int8")!!.medianRtf) == "0.05",
        )
        assertTrue(
            "Distil median RTF must round to the documented 0.18",
            String.format(java.util.Locale.ROOT, "%.2f", ModelQualityFacts.forVariant("whisper", "distil-large-v3-it")!!.medianRtf) == "0.18",
        )
    }

    @Test
    fun `round5 speed level words map to the block bands, no inversion`() {
        // A silent when-branch swap would print "Very low" beside a 5/5
        // filled scale; this pins band -> string id (code-review round 5).
        assertEquals(R.string.metric_speed_level_1, com.antivocale.app.ui.components.speedLevelRes(1))
        assertEquals(R.string.metric_speed_level_2, com.antivocale.app.ui.components.speedLevelRes(2))
        assertEquals(R.string.metric_speed_level_3, com.antivocale.app.ui.components.speedLevelRes(3))
        assertEquals(R.string.metric_speed_level_4, com.antivocale.app.ui.components.speedLevelRes(4))
        assertEquals(R.string.metric_speed_level_5, com.antivocale.app.ui.components.speedLevelRes(5))
    }

    @Test
    fun `round5 word accuracy is 100 minus WER`() {
        // A sign error would print 103.9% for a 3.9 WER model.
        assertEquals(96.05, ModelMetricScale.wordAccuracyPercent(3.95), 1e-9)
        assertEquals(80.0, ModelMetricScale.wordAccuracyPercent(20.0), 1e-9)
    }

}
