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
 * underscore arm, and folds blank hints to null for its auto default, so
 * it is deliberately NOT a caller).
 *
 * Pure Kotlin, no Android import, so any package may depend on it.
 */
object LanguageTags {
    fun primarySubtag(tag: String): String =
        tag.trim().substringBefore('-').substringBefore('_').lowercase()

    /**
     * TASK-1409 B1-fix (review rule 6): the COMPARISON base of a tag, the
     * ONE comparator every language-membership question folds through (the
     * TinyASR coverage check, the Settings pin state, the picker's phone
     * offering, the pin coercion): the primary subtag with the aliases a
     * phone locale or an engine declaration can spell differently folded
     * to one form. The Norwegian macro (no covers nb and nn) and the two
     * Java legacy spellings (iw = he, in = id) are the pairs the catalog
     * and the platform actually produce; anything else passes through.
     * B1-fix3 (review rule 9): the platform/engine spelling pairs the
     * whisper table forces (Android fil vs the table's tl, Java's jv vs
     * the table's jw) join the same fold, symmetric on both sides.
     */
    fun comparisonBase(tag: String): String = when (val base = primarySubtag(tag)) {
        "iw" -> "he"
        "in" -> "id"
        "nb", "nn" -> "no"
        "fil" -> "tl"
        "jv" -> "jw"
        else -> base
    }

    /** Whether two tags name the same language under [comparisonBase]. */
    fun sameLanguage(a: String, b: String): Boolean =
        comparisonBase(a) == comparisonBase(b)

    /**
     * TASK-1409 B1-fix2 (review rule 1, the cheap region/script tier): the
     * subtags a tag carries past its primary, lowercased, hyphen and
     * underscore both split ("zh-Hans-TW" -> [hans, tw], "sr_latn" ->
     * [latn]); the primary rides along so the Norwegian pair can name its
     * written form by the primary alone ("nn" IS Nynorsk).
     */
    private fun variantSubtags(tag: String): Set<String> =
        tag.trim().lowercase().split('-', '_').toSet()

    /**
     * TASK-1409 B1-fix2: whether [pin] carries a script or region subtag
     * that names the variant [offered] spells, both under one comparison
     * base. The closed pair table covers the forms the shipped packs and
     * the platform actually produce (review-named): the Chinese script
     * split by region (TW/HK write Hant), the Norwegian written forms, the
     * Latin-script Serbian spelling, and the identity script pairs so a
     * pin carrying both script and region still lands on its script.
     * Everything else answers false: dialect names and other regions keep
     * the coarser base tiers (declared residual; the explicit picker
     * choice of script and dialect is tracked as its own task).
     */
    private val variantAffinityPairs: Map<String, String> = mapOf(
        "tw" to "hant", "hk" to "hant",
        "hant" to "hant", "hans" to "hans",
        "nn" to "nynorsk", "nynorsk" to "nynorsk",
        "nb" to "bokmål", "bokmål" to "bokmål",
        "latn" to "latn",
    )

    fun variantAffinity(pin: String, offered: String): Boolean {
        if (!sameLanguage(pin, offered)) return false
        val offeredSubtags = variantSubtags(offered) - comparisonBase(offered)
        if (offeredSubtags.isEmpty()) return false
        return variantSubtags(pin).any { p -> variantAffinityPairs[p] in offeredSubtags }
    }
}
