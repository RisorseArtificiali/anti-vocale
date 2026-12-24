package com.antivocale.app.data.catalog

import com.antivocale.app.transcription.CatalogVariantUi
import com.antivocale.app.transcription.bundledCatalogEntriesForTest
import com.antivocale.app.transcription.seedCatalogForTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * TASK-1223: the removal contract. The gemma-3n variants are GONE from the
 * bundled catalog; the deprecated and requiresAuth parser arms survive for
 * external catalogs (pinned via a synthetic seed), and so do the offering
 * filter, the legacy badge and the disk-presence union the retirement
 * introduced. The installed copies' side of the contract lives in
 * RetiredModelDirsTest.
 */
class CatalogDeprecationTest {

    @Before
    fun seedCatalog() = seedCatalogForTest()

    @After
    fun tearDown() {
        // BundledCatalog's cache is process-global: seeding it empty would
        // poison classes that rely on the lazy real-asset parse
        // (seedCatalogForTest is idempotent and restores the real entries).
        seedCatalogForTest()
    }

    private fun catalog(): List<CatalogEntry> = bundledCatalogEntriesForTest()

    /** The LIVE seeded catalog (BundledCatalog's cache), which reflects a
     *  synthetic seed; [catalog] is the static real-asset parse and cannot. */
    private fun seededCatalog(): List<CatalogEntry> = BundledCatalog.entries()

    /** One synthetic llm-shaped entry: a deprecated AND gated variant beside
     *  a live one (the pre-removal bundled shape the arms must keep serving).
     *  The entry/variant titles inherit mapped resource keys so
     *  CatalogVariantUi.forEntry resolves. */
    private fun seedSyntheticDeprecated(dirName: String = "gemma-3n-e2b") {
        val entry = CatalogEntry(
            id = "test-llm",
            runtime = "litertlm",
            modelType = "",
            family = "",
            display = CatalogDisplay.Resource("llm_backend_name"),
            description = CatalogDisplay.Resource("gemma_advanced_features_description"),
            variants = listOf(
                CatalogVariant(
                    name = "live-variant",
                    dirName = "live-variant",
                    estimatedSizeMB = 1L,
                    source = CatalogSource(kind = "huggingface", repo = "test/live"),
                    files = listOf(CatalogFile(name = "live.litertlm", sha256 = "bb")),
                ),
                CatalogVariant(
                    name = "old-variant",
                    dirName = dirName,
                    estimatedSizeMB = 1L,
                    deprecated = true,
                    requiresAuth = true,
                    source = CatalogSource(kind = "huggingface", repo = "test/old"),
                    files = listOf(CatalogFile(name = "old.litertlm", sha256 = "aa")),
                ),
            ),
        )
        BundledCatalog.seed(listOf(entry))
    }

    @Test
    fun `no gemma-3n variant remains in the bundled catalog`() {
        val names = catalog().flatMap { it.variants }.map { it.name }
        val dirNames = catalog().flatMap { it.variants }.map { it.dirName }
        assertTrue(names.none { it.startsWith("gemma-3n") })
        assertTrue(dirNames.none { it.startsWith("gemma-3n") })
    }

    @Test
    fun `the deprecated and requiresAuth parser arms stay parseable`() {
        // The bundled catalog carries no such variant since the 1.20.0
        // removal; the schema arms exist for external catalogs. Seed one
        // synthetically and verify the parse keeps both flags.
        seedSyntheticDeprecated()
        val variant = seededCatalog().first { it.id == "test-llm" }
            .variants.first { it.name == "old-variant" }
        assertTrue(variant.deprecated)
        assertTrue(variant.requiresAuth)
    }

    @Test
    fun `offered hides a deprecated variant only without a disk-present copy`() {
        seedSyntheticDeprecated()
        assertEquals(listOf("test-llm"), seededCatalog().map { it.id })
        val variants = CatalogVariantUi.forEntry("test-llm")
        val deprecatedName = variants.first { it.deprecated }.variantName

        val freshInstall = CatalogVariantUi.offered(variants, installedVariantNames = emptySet())
        assertTrue(freshInstall.none { it.variantName == deprecatedName })

        val withCopy = CatalogVariantUi.offered(
            variants, installedVariantNames = setOf(deprecatedName))
        assertTrue(withCopy.any { it.variantName == deprecatedName })
        assertEquals(variants.size, withCopy.size)
    }

    @Test
    fun `deprecated cards carry the legacy badge and live ones do not`() {
        seedSyntheticDeprecated()
        val variants = CatalogVariantUi.forEntry("test-llm")
        assertEquals("legacy_model_badge", variants.first { it.deprecated }.badgeKey)
        assertNull(variants.first { !it.deprecated }.badgeKey)
    }

    @Test
    fun `disk presence covers partial, orphaned and mid-download variants`() {
        // A variant with ANY footprint on disk keeps its card (the only
        // Clear surface); the set the filter keys on must therefore union
        // every footprint class, not just full installs. Neutral fixture
        // names since the removal: the semantics are variant-agnostic.
        val state = com.antivocale.app.ui.viewmodel.ModelViewModel.ModelEntryUiState(
            downloadedVariants = setOf("variant-a"),
            orphanedVariants = setOf("variant-b"),
            variantsNeedingExtraction = setOf("variant-c"),
            variantDownloadStates = mapOf(
                "variant-d" to com.antivocale.app.ui.viewmodel.ModelViewModel.VariantDownloadState(
                    partialDownload = com.antivocale.app.data.download.DownloadState.PartiallyDownloaded(
                        bytesDownloaded = 1000L, totalBytes = 4000L, progressPercent = 25)),
            ),
        )
        assertEquals(
            setOf("variant-a", "variant-b", "variant-c", "variant-d"),
            state.diskPresentVariantNames,
        )
    }
}
