package com.antivocale.app.transcription

import com.antivocale.app.data.catalog.BundledCatalog

/**
 * TASK-1319: the ONE cross-language sibling rule for the Cohere entry,
 * shared by the two sites that switch a Cohere variant behind the user's
 * back: the orchestrator's corrupt-bundle heal (TASK-1177, born there as
 * the orchestrator-private cohereVariantLanguages plus an inlined
 * intersection) and the Models-tab delete fallback that re-saves a
 * sibling when the deleted variant was the saved one. Every Cohere
 * variant is a distinct single-language bundle, and the sibling
 * resolution both sites ride ([SherpaModelManager.resolveActiveModelPath])
 * picks catalog order with no language check, so an unguarded switch
 * would silently decode the user's language with the wrong model. A
 * sibling may take over only when it SHARES a language with the variant
 * that just left the lane (the corrupt one for the heal, the deleted one
 * for the delete arm); anything else answers false and the caller takes
 * its honest no-model arm.
 *
 * The derivation is pure catalog data ([BundledCatalog] via the entry's
 * [com.antivocale.app.data.catalog.CatalogEntry.languagesFor]): a dir
 * name that names no catalog variant answers an empty set, and an empty
 * set on either side means "cannot vouch", so the guard fails CLOSED
 * (no switch). No second copy of this rule may appear; a third switch
 * site joins this object, not a new derivation.
 *
 * Dormant branch, on record (code review, TASK-1319): every cohere
 * variant in today's catalog declares exactly one language and the sets
 * are pairwise disjoint, so a TRUE answer requires two variants that
 * share a language and no such pair exists yet: the compatible arm of
 * both callers runs only when a future multilingual variant ships, and
 * that catalog change must land its own coverage for the takeover arm.
 */
internal object CohereVariantLanguages {

    /**
     * The language set of a Cohere variant dir, for the sibling switch's
     * cross-language guard (TASK-1177 wording, unchanged by the move).
     * Empty when the dir names no variant (the conservative answer: no
     * switch).
     */
    fun ofDirName(dirName: String): Set<String> {
        val entry = BundledCatalog.byId(BuiltInBackendIds.COHERE_TRANSCRIBE) ?: return emptySet()
        val variant = entry.variants.firstOrNull { it.dirName == dirName } ?: return emptySet()
        return entry.languagesFor(variant).toSet()
    }

    /**
     * May the sibling at [siblingDirName] take over for the variant that
     * just left the lane ([departedDirName], the corrupt or deleted
     * variant's dir name; null when the caller cannot name it)? True only
     * when both sides resolve a non-empty language set that intersects.
     */
    fun siblingSharesLanguage(departedDirName: String?, siblingDirName: String): Boolean {
        val departed = departedDirName?.let(::ofDirName) ?: emptySet()
        val sibling = ofDirName(siblingDirName)
        return departed.isNotEmpty() && sibling.isNotEmpty() &&
            departed.intersect(sibling).isNotEmpty()
    }
}
