package com.antivocale.app.data.catalog

import com.antivocale.app.transcription.CatalogVariantUi
import com.antivocale.app.transcription.bundledCatalogEntriesForTest
import com.antivocale.app.transcription.seedCatalogForTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * TASK-1222: the deprecation contract. A deprecated variant leaves the
 * offering (nobody without a disk-present copy may see it) while everything
 * an installed copy needs keeps working until the 1.20.0 removal.
 */
class CatalogDeprecationTest {

    @Before
    fun seedCatalog() = seedCatalogForTest()

    private fun catalog(): List<CatalogEntry> = bundledCatalogEntriesForTest()

    @Test
    fun `exactly the two gemma-3n variants are deprecated`() {
        val deprecated = catalog().flatMap { it.variants }.filter { it.deprecated }
        assertEquals(
            listOf("gemma-3n-e2b", "gemma-3n-e4b"),
            deprecated.map { it.dirName }.sorted(),
        )
        // The gated-repo flag the deprecation obsoletes stays parseable:
        // removal edits the offering, not the variant schema.
        assertTrue(deprecated.all { it.requiresAuth })
    }

    @Test
    fun `offered hides a deprecated variant only without a disk-present copy`() {
        val llm = catalog().first { it.id == "llm" }
        val variants = CatalogVariantUi.forEntry("llm")
        val deprecatedNames = llm.variants.filter { it.deprecated }.map { it.name }
        val liveName = llm.variants.first { !it.deprecated }.name

        val freshInstall = CatalogVariantUi.offered(variants, installedVariantNames = emptySet())
        assertTrue(freshInstall.none { it.variantName in deprecatedNames })
        assertTrue(freshInstall.any { it.variantName == liveName })

        val withCopies = CatalogVariantUi.offered(variants, installedVariantNames = deprecatedNames.toSet())
        assertTrue(withCopies.any { it.variantName in deprecatedNames })
        assertEquals(variants.size, withCopies.size)
    }

    @Test
    fun `deprecated cards carry the legacy badge and live ones do not`() {
        val variants = CatalogVariantUi.forEntry("llm")
        assertEquals("legacy_model_badge", variants.first { it.deprecated }.badgeKey)
        assertNull(variants.first { !it.deprecated }.badgeKey)
    }

    @Test
    fun `disk presence covers partial, orphaned and mid-download variants`() {
        // Fable F1: a deprecated variant with ANY footprint on disk keeps
        // its card (the only Clear surface); the set the filter keys on must
        // therefore union every footprint class, not just full installs.
        val state = com.antivocale.app.ui.viewmodel.ModelViewModel.ModelEntryUiState(
            downloadedVariants = setOf("gemma-4-e2b"),
            orphanedVariants = setOf("gemma-3n-e2b"),
            variantsNeedingExtraction = setOf("whisper-turbo"),
            variantDownloadStates = mapOf(
                "gemma-3n-e4b" to com.antivocale.app.ui.viewmodel.ModelViewModel.VariantDownloadState(
                    partialDownload = com.antivocale.app.data.download.DownloadState.PartiallyDownloaded(
                        bytesDownloaded = 1000L, totalBytes = 4000L, progressPercent = 25)),
            ),
        )
        assertEquals(
            setOf("gemma-4-e2b", "gemma-3n-e2b", "whisper-turbo", "gemma-3n-e4b"),
            state.diskPresentVariantNames,
        )
    }
}
