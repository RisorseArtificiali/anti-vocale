package com.antivocale.app.transcription

import com.antivocale.app.testing.RepoFiles
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.catalog.CatalogEntry
import com.antivocale.app.data.catalog.ModelCatalogJson

/**
 * Seeds [BundledCatalog] from the real bundled asset (read from disk) for unit
 * tests that drive catalog-dependent code (registry, managers, downloaders)
 * without Android assets. Mirrors the probe in
 * [TranscriptionOrchestratorTestBase] / [com.antivocale.app.data.catalog.BundledModelCatalogTest].
 * Idempotent: [BundledCatalog.seed] simply replaces the cache.
 */
fun seedCatalogForTest() {
    BundledCatalog.seed(bundledCatalogEntriesForTest())
}

/**
 * The parsed entries of the real bundled models_catalog.json, the one asset
 * probe for tests that reason about the catalog itself (metadata policy,
 * fixtures contract) without seeding the singleton. TASK-413: the
 * metadata-policy tests own no private copy of this probe.
 */
fun bundledCatalogEntriesForTest(): List<CatalogEntry> = parsedCatalog

/** Parsed once per JVM: the entries are immutable, so every test shares them. */
private val parsedCatalog: List<CatalogEntry> =
    ModelCatalogJson.parseCatalog(
        RepoFiles.resolve("src/main/assets/models_catalog.json").readText())

/**
 * TASK-1409 B1-fix (/simplify round), generalized B2: the ONE catalog
 * variant staging. Writes the UNPACKED file names under the entry's
 * storage root ("<root>/<storageDir ?: id>/<dirName>"), with the shapes
 * the manager's dir validity and the loader's pin gate read (the .onnx
 * carries the protobuf first byte the structural validator accepts, the
 * shared fixture convention). Replaces the per-file copies that had
 * drifted byte shapes. [variantName] null stages the entry's declared
 * default variant ([CatalogEntry.defaultVariant]).
 */
fun stageCatalogVariant(root: java.io.File, entryId: String, variantName: String? = null): java.io.File {
    val entry = BundledCatalog.byId(entryId)
        ?: throw IllegalStateException("bundled catalog is missing the $entryId entry")
    val variant = variantName?.let { entry.variant(it) } ?: entry.defaultVariant
    val dir = java.io.File(java.io.File(root, entry.storageDir ?: entryId), variant.dirName)
    dir.mkdirs()
    com.antivocale.app.data.download.CatalogGunzip.requiredFileNames(variant).forEach { name ->
        val f = java.io.File(dir, name)
        if (name.endsWith(".onnx")) {
            f.writeBytes(ByteArray(2048).also { it[0] = 0x08 })
        } else {
            f.writeBytes(byteArrayOf(1))
        }
    }
    return dir
}

/** The tinyasr twin over [stageCatalogVariant]: one pack by variant name. */
fun stageTinyasrPack(root: java.io.File, variantName: String): java.io.File =
    stageCatalogVariant(root, BuiltInBackendIds.TINYASR, variantName)
