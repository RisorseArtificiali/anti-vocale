package com.antivocale.app.util

/**
 * The primary language subtag of a BCP 47 tag: the part before the first
 * region/script/variant separator, lowercased. "it-IT", "it_IT" and "IT"
 * all answer "it"; "zh-Hant-TW" answers "zh"; a blank tag answers "".
 *
 * The ONE shared normalization (TASK-1400): the entity extractor's grammar
 * lookup, the curated-profile lookup and the release-notes tag resolution
 * all ride it. Callers whose own shape differs keep it: a site may switch
 * to this helper only when the result is identical for every input it can
 * receive (OpenTranscribeProviderService cuts before trimming, has no
 * underscore arm, and folds blank hints to null for its auto default, so it
 * is deliberately NOT a caller).
 *
 * Pure Kotlin, no Android import, so any package may depend on it.
 */
object LanguageTags {
    fun primarySubtag(tag: String): String =
        tag.trim().substringBefore('-').substringBefore('_').lowercase()
}
