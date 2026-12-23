package com.antivocale.app.testing

import android.content.Context
import android.content.res.AssetManager
import com.antivocale.app.data.catalog.BundledCatalog
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.File

/**
 * TASK-1166: the ModelViewModel house Context scaffold, hoisted from the
 * suites that had pasted it (OrphanSweep, ActiveModel, SavedPathPresence,
 * UseModelPersistence; ExternalImport takes the Context half only). The
 * two halves are separate because not every suite wants the catalog
 * attached: the external-import suite mocks the Context only, and handing
 * it the catalog half would change what its ViewModel init resolves (a
 * test-environment change, not a hoist). Sibling suites still carrying
 * their own pastes (Demotion, LitertLm, the bundle pair's patched-catalog
 * variant) are tracked in the TASK-1166 notes, not migrated.
 */

/** A relaxed [Context] whose filesDir points at [dir] and whose
 *  getString renders as "str:<resId>[:<args>]" so assertions can tell
 *  resources apart without Robolectric. The vararg arrives in args[1] as
 *  a single Array; render its elements. (The parameter must not be named
 *  filesDir: inside every { ... } it would shadow the Context property
 *  the stub targets, and mockk rejects the non-call.) */
internal fun mockStrContext(dir: File): Context =
    mockk<Context>(relaxed = true) {
        every { filesDir } returns dir
        every { getString(any()) } answers { "str:${args[0]}" }
        every { getString(any(), *anyVararg()) } answers {
            val formatArgs = (args.getOrNull(1) as? Array<*>)?.joinToString(",") ?: ""
            "str:${args[0]}:$formatArgs"
        }
    }

/** Serves the REAL bundled catalog through [context]'s AssetManager and
 *  attaches it to [BundledCatalog], so the catalog-driven downloaders
 *  resolve real entries (read from disk, the same probing as
 *  BundledModelCatalogTest) and the Context round-trips as its own
 *  applicationContext. The catalog is read once per attach and every
 *  open() streams a fresh copy of the same bytes; [BundledCatalog] then
 *  caches process-wide, so the attachment outlives the suite's teardown
 *  (only the bundle pair re-seeds it). */
internal fun attachBundledCatalog(context: Context) {
    val catalogJson = RepoFiles.readText("src/main/assets/models_catalog.json")
    val assetManager = mockk<AssetManager>(relaxed = true)
    every { assetManager.open(any()) } answers {
        ByteArrayInputStream(catalogJson.toByteArray(Charsets.UTF_8))
    }
    every { context.assets } returns assetManager
    every { context.applicationContext } returns context
    BundledCatalog.attach(context)
}
