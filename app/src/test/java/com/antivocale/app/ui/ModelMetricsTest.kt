package com.antivocale.app.ui

import com.antivocale.app.transcription.CatalogVariantUi
import com.antivocale.app.transcription.bundledCatalogEntriesForTest
import com.antivocale.app.transcription.seedCatalogForTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * TASK-1179: the metric comparison block's pure core. Pins the 5-block scale
 * band edges exactly (the AC's calibrated thresholds), the default-variant
 * display rule, the measured-facts provenance, the catalog-derived language
 * counts (Qwen3 59 not 8, Whistle 7 not 100+), and the badge uniqueness on
 * the real catalog (one winner per category).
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

    // ==================== badge assignment (AC#4) ====================

    @Test
    fun `exactly one winner per category on the real catalog`() {
        val winners = MetricAwards.winners()
        MetricAward.entries.forEach { award ->
            assertEquals(
                "category $award must have exactly one winner (ties would need a copy review)",
                1,
                winners.getValue(award).size,
            )
        }
        assertEquals(setOf("gigaam"), winners.getValue(MetricAward.SPEED))
        assertEquals(setOf("sherpa-onnx"), winners.getValue(MetricAward.ACCURACY))
        assertEquals(setOf("whistle"), winners.getValue(MetricAward.COMPACTNESS))
        assertEquals(setOf("llm"), winners.getValue(MetricAward.MULTILINGUAL))
        // Every winner's displayed value is the strict best.
        val entries = bundledCatalogEntriesForTest().associateBy { it.id }
        val displayed = entries.values.associate { it.id to ModelCardMetrics.forEntry(it) }
        assertEquals(
            displayed.values.mapNotNull { it.facts?.medianRtf }.min(),
            displayed.getValue("gigaam").facts!!.medianRtf,
            1e-12,
        )
        assertEquals(
            displayed.values.mapNotNull { it.facts?.werPercent }.min(),
            displayed.getValue("sherpa-onnx").facts!!.werPercent,
            1e-12,
        )
        assertEquals(
            displayed.values.minOf { it.sizeMb },
            displayed.getValue("whistle").sizeMb,
        )
        assertEquals(
            displayed.values.maxOf { it.languageCount },
            displayed.getValue("llm").languageCount,
        )
    }

    @Test
    fun `an unmeasured entry never wins a measurement badge`() {
        val winners = MetricAwards.winners()
        assertTrue("qwen3-asr" !in winners.getValue(MetricAward.SPEED))
        assertTrue("qwen3-asr" !in winners.getValue(MetricAward.ACCURACY))
        assertTrue("nemotron-streaming" !in winners.getValue(MetricAward.SPEED))
    }

    @Test
    fun `a build-hidden entry cannot win a badge the visible cards cannot show`() {
        // The stub-whistle build: whistle is filtered from the tab, so the
        // compactness badge moves to the smallest VISIBLE download instead
        // of silently vanishing.
        val visible = bundledCatalogEntriesForTest().map { it.id }.filter { it != "whistle" }.toSet()
        val winners = MetricAwards.winners(visible)
        assertEquals(setOf("gigaam"), winners.getValue(MetricAward.COMPACTNESS))
        assertEquals(setOf("sherpa-onnx"), winners.getValue(MetricAward.ACCURACY))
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
    fun `forEntry returns the union of that entry's badges`() {
        assertEquals(setOf(MetricAward.ACCURACY), MetricAwards.forEntry("sherpa-onnx"))
        assertEquals(setOf(MetricAward.SPEED), MetricAwards.forEntry("gigaam"))
        assertEquals(setOf(MetricAward.COMPACTNESS), MetricAwards.forEntry("whistle"))
        assertEquals(setOf(MetricAward.MULTILINGUAL), MetricAwards.forEntry("llm"))
        assertEquals(emptySet<MetricAward>(), MetricAwards.forEntry("whisper"))
    }
}
