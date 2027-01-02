package com.antivocale.app.transcription

/**
 * Language metadata for the model filter feature.
 *
 * Contains per-backend language support sets (ISO 639-1 codes)
 * and a curated list of filter codes for the UI dropdown. Display names come
 * from the platform ICU data via [com.antivocale.app.util.LanguageNames].
 */
object Language {

    /** Languages shown in the filter dropdown (~50 most useful). */
    val FILTER_ENTRIES: List<String> = listOf(
        "af", "ar", "az", "be", "bg", "bn", "ca", "cs", "cy", "da",
        "de", "el", "en", "es", "et", "eu", "fa", "fi", "fr", "gl",
        "gu",
        "he", "hi", "hr", "hu", "id", "it", "ja", "ka", "ko", "lt",
        "lv", "mk", "ms", "mr", "nl", "no", "pl", "pt", "ro", "ru", "sk",
        "sl", "sq", "sr", "sv", "sw", "ta", "te", "th", "tr", "uk", "ur",
        "uz", "vi", "zh",
    )

    /**
     * TASK-790: [FILTER_ENTRIES] ordered by the endonym the user reads, not
     * by code (code order rendered "Suomi" beside the F codes). One order
     * shared by every picker that renders endonyms: the Models-tab filter
     * bar and the import dialogs' language dropdowns. Collated at READ time
     * with the ACTIVE APP locale (the LanguageOptions precedent, TASK-353:
     * the app switches locale without a restart, so a per-process lazy would
     * freeze the first locale's order). PRIMARY strength: case- and
     * diacritic-insensitive, script-aware.
     */
    fun entriesByEndonym(locale: java.util.Locale): List<String> {
        val collator = java.text.Collator.getInstance(locale)
        collator.strength = java.text.Collator.PRIMARY
        return FILTER_ENTRIES.sortedWith(
            compareBy(collator) { com.antivocale.app.util.LanguageNames.nativeLanguageName(it) })
    }

    /**
     * Road test 2026-10-08 (maintainer direction): the languages a repo-URL
     * import supports, derived from the model/repo NAME when nothing else
     * declares them. Whole-token matches only, against the filter's code
     * set, the derivation-only codes below, and each code's English display
     * name: "paraformer-zh" -> zh, "moonshine-base-uk" -> uk,
     * "whisper-small-english" -> en. Substrings never match ("decoder" is
     * not de); unknown names yield an empty list and the card honestly
     * shows no languages.
     */
    private val filterCodes: Set<String> by lazy { FILTER_ENTRIES.toSet() }

    /**
     * TASK-1417 #3: codes the name derivation recognizes that the filter
     * dropdown deliberately does NOT offer. The dropdown's coverage pin
     * (LanguageFilterTest) unions the bundled families' sets only, and yue
     * is in none of them (the external-import [SENSE_VOICE] table and the
     * tinyasr pack that lists yue both sit outside that union), but
     * sherpa's SenseVoice accepts the code and the usual sherpa repo name
     * carries it (sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17):
     * without this set a repo-name import of that model derives
     * [zh, en, ja, ko] and a yue pin falls to detection instead of matching
     * the record. Like filter codes, these derive through both the code
     * token and the English display name ([codeByEnglishName] reads them
     * too).
     */
    private val derivationOnlyCodes: Set<String> = setOf("yue")

    private val codeByEnglishName: Map<String, String> by lazy {
        (FILTER_ENTRIES + derivationOnlyCodes).associateBy {
            java.util.Locale.forLanguageTag(it).getDisplayLanguage(java.util.Locale.ENGLISH).lowercase()
        }
    }

    /**
     * Two-letter codes that are ordinary English words: matched as bare
     * tokens they fire on names like "hi-res" or "asr-no-vad" and pin a
     * language the model does not speak (code review F3). These languages
     * still derive through their English names ("hindi", "norwegian").
     */
    private val wordlikeCodes: Set<String> = setOf("be", "hi", "id", "mr", "no")

    fun deriveLanguageHintsFromName(name: String): List<String> {
        val tokens = name.lowercase().split('_', '-', '.', ' ', '+')
        val found = LinkedHashSet<String>()
        for (token in tokens) {
            when {
                (token in filterCodes || token in derivationOnlyCodes) &&
                    token !in wordlikeCodes -> found.add(token)
                codeByEnglishName.containsKey(token) -> found.add(codeByEnglishName.getValue(token))
            }
        }
        return found.toList()
    }

    /**
     * TASK-685 (GH #112): the first-run favorite seed. The interface
     * language becomes the initial Models-filter favorite when the filter
     * itself offers it: [FILTER_ENTRIES] is the exact set the dropdown
     * renders, and every entry is covered by at least one bundled catalog
     * model (pinned by LanguageFilterTest), so a seeded filter never renders
     * an empty tab. Null = no seed. Interface language ONLY for v1: on a
     * true first run no received-note languages exist yet (design decision
     * recorded in TASK-685). This fills the favorites suggestion only; the
     * decode-language preference is never written by it (TASK-457 no-pin).
     */
    fun onboardingFavoriteSeed(
        interfaceLanguage: String?,
        offered: Collection<String> = FILTER_ENTRIES,
    ): String? = interfaceLanguage?.trim()?.takeIf { it.isNotEmpty() && it in offered }

    // ==================== Per-backend language sets ====================

    /** Whisper Small/Turbo/Medium: 99 languages. TASK-944 audit: the shipped
     *  ONNX encoders carry all_language_codes metadata (turbo 100 incl. yue,
     *  small/medium 99); eo and ug are in neither set (pinning them made
     *  sherpa exit the process), so they are trimmed. yue is a turbo-only
     *  product call, deliberately not added. */
    val WHISPER_MULTILINGUAL: Set<String> = setOf(
        "af", "am", "ar", "as", "az", "ba", "be", "bg", "bn", "bo",
        "br", "bs", "ca", "cs", "cy", "da", "de", "el", "en",
        "es", "et", "eu", "fa", "fi", "fo", "fr", "gl", "gu", "ha",
        "haw", "he", "hi", "hr", "ht", "hu", "hy", "id", "is", "it",
        "ja", "jw", "ka", "kk", "km", "kn", "ko", "la", "lb", "ln",
        "lo", "lt", "lv", "mg", "mi", "mk", "ml", "mn", "mr", "ms",
        "mt", "my", "ne", "nl", "nn", "no", "oc", "pa", "pl", "ps",
        "pt", "ro", "ru", "sa", "sd", "si", "sk", "sl", "sn", "so",
        "sq", "sr", "su", "sv", "sw", "ta", "te", "tg", "th", "tk",
        "tl", "tr", "tt", "uk", "ur", "uz", "vi", "yi", "yo",
        "zh",
    )

    /** Whisper Distil-Large-V3-IT: Italian only. */
    val WHISPER_DISTIL_IT: Set<String> = setOf("it")

    /** SenseVoice: the ONLY codes sherpa accepts. Read on the pinned source
     *  (commit 4d40f91e): sherpa-onnx/csrc/offline-sense-voice-model-config.cc,
     *  ValidateOfflineSenseVoiceModelConfig returns false for any non-empty
     *  language outside this set, and offline-recognizer.cc's
     *  ValidateOfflineRecognizerConfig folds that false into a failed
     *  recognizer creation, so an outside code is a MODEL LOAD ERROR, never a
     *  silent degradation (B1-fix3: this family is Strict, not Lenient).
     *  The blank value is the auto-detect sentinel (empty means auto there
     *  too, so it never needs a row in this table). */
    val SENSE_VOICE: Set<String> = setOf("auto", "zh", "en", "ja", "ko", "yue")

    /** Qwen3-ASR 0.6B: 52 languages (Qwen model card). */
    val QWEN3_ASR: Set<String> = setOf(
        "af", "am", "ar", "az", "be", "bg", "bn", "bs", "ca", "cs",
        "cy", "da", "de", "el", "en", "es", "et", "eu", "fa", "fi",
        "fr", "gl", "gu", "he", "hi", "hr", "hu", "id", "it", "ja",
        "jv", "ka", "kk", "ko", "lt", "lv", "mk", "ml", "ms", "nl",
        "no", "pl", "pt", "ro", "ru", "sk", "sl", "sq", "sr", "sv",
        "sw", "ta", "th", "tr", "uk", "ur", "uz", "vi", "zh",
    )

    /** Parakeet TDT: 25 languages per the NVIDIA model card (which lists
     *  neither tr nor no, and does list lt and mt). Mirrors the catalog
     *  entry's languages array; pinned equal by BundledModelCatalogTest. */
    val PARAKEET: Set<String> = setOf(
        "de", "en", "es", "fr", "it", "nl", "pl", "pt", "ro", "ru",
        "sv", "uk", "cs", "bg", "hr", "da", "fi", "el", "hu",
        "sk", "sl", "et", "lv", "lt", "mt",
    )

    /** GigaAM v4: Russian and English (E2E RNNT, Sber; the bilingual head
     *  also carries accented/L2 English, TASK-1082 slot swap). */
    val GIGAAM: Set<String> = setOf("ru", "en")

    /** Gemma models: broad multilingual (140+ languages). */
    val GEMMA: Set<String> = setOf(
        "af", "am", "ar", "as", "az", "be", "bg", "bn", "bs", "ca",
        "cs", "cy", "da", "de", "el", "en", "eo", "es", "et", "eu",
        "fa", "fi", "fo", "fr", "ga", "gd", "gl", "gu", "ha", "he",
        "hi", "hr", "ht", "hu", "hy", "id", "ig", "is", "it", "ja",
        "ka", "kk", "km", "kn", "ko", "la", "lb", "lo", "lt", "lv",
        "mg", "mi", "mk", "ml", "mn", "mr", "ms", "mt", "my", "ne",
        "nl", "nn", "no", "ny", "oc", "pa", "pl", "ps", "pt", "ro",
        "ru", "rw", "sa", "sd", "si", "sk", "sl", "sn", "so", "sq",
        "sr", "st", "su", "sv", "sw", "ta", "te", "tg", "th", "ti",
        "tk", "tl", "tr", "tt", "ug", "uk", "ur", "uz", "vi", "wo",
        "xh", "yi", "yo", "zh", "zu",
    )

    /** Nemotron 3.5 streaming multilingual — languages the model conditions on
     *  (derived from its ONNX prompt_dictionary; see docs/sherpa-onnx-multilingual-validation.ipynb). */
    val NEMOTRON: Set<String> = setOf(
        "en", "es", "zh", "hi", "ar", "fr", "de", "ja", "ru", "pt",
        "ko", "it", "nl", "pl", "tr", "uk", "ro", "el", "cs", "hu",
        "sv", "da", "fi", "no", "sk", "hr", "bg", "lt", "th", "vi",
        "id", "ms", "bn", "ur", "fa", "ta", "sw", "af", "et", "lv",
        "sl", "he", "az", "ka", "uz",
    )
}
