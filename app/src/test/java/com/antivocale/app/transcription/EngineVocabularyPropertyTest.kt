package com.antivocale.app.transcription

import com.antivocale.app.data.ExternalModelEntryJson
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelSource
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.testing.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TASK-1409 B1-fix3 (review rule 8): the vocabulary tests assert against
 * LITERAL tables copied from the pinned sherpa-onnx source (commit
 * 4d40f91e, v2.0.4), never against the sets the production code folds
 * through: a test that compares the function with its own table passes
 * with the wrong table too. Sources:
 * - Whisper: sherpa-onnx/csrc/offline-whisper-model-config.cc,
 *   GetAllWhisperLanguageCodes(), kLanguageCodes (99 codes; the greedy
 *   decoder EXIT(-1)s on a lang2id miss,
 *   offline-whisper-greedy-search-decoder.cc Decode).
 * - SenseVoice: sherpa-onnx/csrc/offline-sense-voice-model-config.cc,
 *   ValidateOfflineSenseVoiceModelConfig (auto, zh, en, ja, ko, yue; any
 *   other non-empty code FAILS the recognizer creation).
 * The pin corpus covers the sentinels, the phone pin, regional spellings,
 * the alias pairs, and invalid record options.
 */
class EngineVocabularyPropertyTest {

    /**
     * LITERAL copy of sherpa's kLanguageCodes at 4d40f91e
     * (offline-whisper-model-config.cc, GetAllWhisperLanguageCodes).
     */
    private val sherpaWhisperCodes: Set<String> = setOf(
        "hi", "cy", "oc", "so", "fr", "az", "eu", "ba", "no", "as", "nl",
        "bn", "es", "ml", "km", "mk", "sq", "mt", "et", "ms", "tr", "bg",
        "ps", "br", "ht", "tt", "tk", "la", "de", "ur", "ro", "fa", "uk",
        "mg", "lo", "sr", "yo", "id", "da", "pt", "nn", "sn", "sa", "sd",
        "gl", "ja", "pl", "ru", "ko", "ne", "kn", "zh", "be", "ca", "el",
        "it", "hu", "lt", "ta", "is", "jw", "fi", "bo", "sv", "mi", "hr",
        "bs", "yi", "sk", "lv", "af", "vi", "ha", "mn", "cs", "sl", "pa",
        "su", "ka", "ln", "lb", "sw", "en", "tl", "hy", "te", "he", "my",
        "haw", "fo", "kk", "si", "tg", "th", "ar", "am", "mr", "uz", "gu")

    /**
     * LITERAL copy of sherpa's sense-voice Validate set at 4d40f91e
     * (offline-sense-voice-model-config.cc,
     * ValidateOfflineSenseVoiceModelConfig). The blank sentinel needs no
     * row: an empty language means auto there too.
     */
    private val sherpaSenseVoiceCodes: Set<String> =
        setOf("auto", "zh", "en", "ja", "ko", "yue")

    /** The sherpa config subtype the family actually builds (nothing in
     *  this test reads it, but a whisper modelType on a canary fixture is
     *  misleading fixture data). */
    private fun modelTypeOf(family: ModelFamily): String = when (family) {
        ModelFamily.WHISPER -> "whisper"
        ModelFamily.SENSE_VOICE -> "sense_voice"
        ModelFamily.CANARY -> "canary"
        ModelFamily.CTC -> "nemo_ctc"
        ModelFamily.MOONSHINE -> "moonshine"
        else -> "nemo_transducer"
    }

    private fun record(
        family: ModelFamily,
        languages: List<String>,
        options: Map<String, String> = emptyMap(),
    ) = ExternalModelRecord(
        id = "vocab", displayName = "Vocab fixture", dir = "/vocab",
        family = family, modelType = modelTypeOf(family), languages = languages,
        source = ExternalModelSource.LOCAL, sourceUrl = null, files = emptyMap(),
        sizeBytes = 0, importedAt = 0, options = options, streaming = false,
    )

    // ---- The shipped external catalog never leaves the LITERAL tables ----

    @Test
    fun `every shipped external catalog entry resolves every pin into the LITERAL sherpa tables`() {
        val catalogDir = RepoFiles.resolve("src/main/assets/external-catalog")
        val entries = catalogDir.listFiles { f -> f.extension == "json" }
            ?.filter { !it.name.startsWith("index") }
            ?: error("no external catalog at ${catalogDir.absolutePath}")
        assertTrue("the property needs the shipped entries (found ${entries.size})", entries.isNotEmpty())
        for (file in entries) {
            val entry = ExternalModelEntryJson.parse(file.readText())
            val shipped = record(entry.family, entry.languages, entry.options)
            val support = ModelFamilySupport.forFamily(entry.family)
            for (pin in pins) {
                val value = TranscriptionLanguagePolicy.externalConfigLanguage(shipped, pin)
                when (support.languageVocabulary) {
                    is DestinationVocabulary.Strict -> when (entry.family) {
                        // The two strict families carry the LITERAL tables.
                        ModelFamily.WHISPER -> assertTrue(
                            "${file.name} pin=$pin left sherpa's kLanguageCodes: '$value'",
                            value.isEmpty() || value in sherpaWhisperCodes)
                        ModelFamily.SENSE_VOICE -> assertTrue(
                            "${file.name} pin=$pin left sherpa's Validate set: '$value'",
                            value.isEmpty() || value in sherpaSenseVoiceCodes)
                        else -> error("unexpected strict family ${entry.family}")
                    }
                    // A lenient destination (canary) receives the rule-4 fold:
                    // the pin only when it matches a declared language, the
                    // record's own default otherwise (never a raw unmatched
                    // pin: that is the pin the engine falls back from).
                    is DestinationVocabulary.Lenient -> {
                        val expected = canaryFold(entry.languages, entry.options, pin)
                        assertEquals("${file.name} pin=$pin", expected, value)
                    }
                    is DestinationVocabulary.None -> assertEquals(
                        "${file.name} pin=$pin reached an incapable engine", "", value)
                }
            }
        }
    }

    /** The rule-4 lenient fold, spelled out for the ASSERTION with plain
     *  string arithmetic (never the production matcher): the first
     *  DECLARED code the pin names (same code or a regional spelling)
     *  reduced to its BASE (sherpa's canary tokens are two-letter
     *  <|xx|> only, ParseCanaryLangToken at 4d40f91e), else the record's
     *  own default (the option, else en when the record declares it, else
     *  the FIRST declared language, all reduced to the base; the en floor
     *  only when the record declares nothing). */
    private fun canaryFold(declared: List<String>, options: Map<String, String>, pin: String): String {
        // The BASE reduction rides the SHARED comparisonBase normalization
        // (not a re-spelled substring): the mirror cannot diverge from
        // production on aliases and underscores.
        fun base(code: String) = com.antivocale.app.util.LanguageTags.comparisonBase(code)
        val default = options["canary.language"]?.let(::base)
            ?: base(declared.firstOrNull { base(it) == "en" } ?: declared.firstOrNull() ?: "en")
        // A record declaring NOTHING carries the pin as its BASE code too
        // (the same two-letter <|xx|> rule).
        if (declared.isEmpty()) return pin.trim().ifBlank { default }.let(::base)
        val p = pin.trim().lowercase()
        if (p.isEmpty()) return default
        return declared.firstOrNull { d ->
            val dl = d.lowercase()
            dl == p || dl.startsWith("$p-") || p.startsWith("$dl-")
        }?.let(::base) ?: default
    }

    // ---- The pin corpus: TinyASR's codes plus the review's stressors ----

    private val pins: Set<String> by lazy {
        val packCodes = bundledCatalogEntriesForTest()
            .first { it.id == BuiltInBackendIds.TINYASR }
            .variants.flatMap { it.languages }.toSet()
        packCodes + setOf(
            "pt-BR", "zh-TW", "iw", "in", "nb", "nn", "gsw",
            TranscriptionLanguagePolicy.PREF_AUTO,
            TranscriptionLanguagePolicy.PREF_SYSTEM,
            TranscriptionLanguagePolicy.PREF_PHONE,
            // B2 (review residual, cheap): the spellings the folds see in the
            // wild but no pack declares verbatim (zh and yue as bare pins,
            // the Norwegian written-form pin).
            "", " ", "fil", "jv", "de-CH", "IT", "zh", "yue", "nn-NO")
    }

    // ---- Fixed cases: the reviewer's named rule-4 outcomes ----

    @Test
    fun `a pin the record cannot serve keeps the record default`() {
        // canary-german declares de: a global it pin stays de (today's raw
        // pass made sherpa fall back to en).
        assertEquals("de", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.CANARY, listOf("de")), "it"))
        // A German-only whisper under a global it pin decodes German, not
        // Italian (the B1-fix2 fold coerced it onto the 99-code table and
        // forced the wrong language).
        assertEquals("de", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.WHISPER, listOf("de")), "it"))
        // SenseVoice: a pin outside the Validate set must never reach the
        // engine (every request would fail the recognizer creation); the
        // record's own default is the blank auto sentinel.
        assertEquals("", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.SENSE_VOICE, listOf("zh", "en")), "it"))
        assertEquals("zh", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.SENSE_VOICE, listOf("zh", "en")), "zh"))
        // B1-fix4 rule 1's shared ladder (code review F5): a single declared
        // in-set language with no option IS the record's default, exactly
        // like whisper and canary; the shipped record (5 languages) detects.
        assertEquals("ja", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.SENSE_VOICE, listOf("ja")), TranscriptionLanguagePolicy.PREF_AUTO))
    }

    @Test
    fun `a pin matching a declared language carries with the scale`() {
        // pt over [en, pt-BR] answers pt on the whisper table.
        assertEquals("pt", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.WHISPER, listOf("en", "pt-BR")), "pt"))
        // Canary 1B declares it: the pin it reaches the engine.
        assertEquals("it", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.CANARY, listOf("en", "it")), "it"))
        // A regional pin reduces onto the base the table knows.
        assertEquals("de", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.WHISPER, listOf("en", "de")), "de-CH"))
        // B1-fix4 (review rule 2): a lenient destination carries the BASE
        // code, never the declared regional spelling (sherpa's canary
        // tokens are two-letter <|xx|> only, ParseCanaryLangToken at
        // 4d40f91e; a pt-BR identity degrades to en inside the engine).
        assertEquals("pt", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.CANARY, listOf("en", "pt-BR")), "pt"))
        assertEquals("pt", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.CANARY, listOf("en", "pt-BR")), "pt-BR"))
    }

    @Test
    fun `a declared code the vocabulary lacks falls back to the record default not detection`() {
        // The shipped swiss-german whisper entry: gsw matches a declared
        // language but the table refuses it, so the record's own working
        // language (de) decodes, never bare detection.
        val swiss = record(ModelFamily.WHISPER, listOf("gsw", "de-CH"),
            options = mapOf("whisper.language" to "de"))
        assertEquals("de", TranscriptionLanguagePolicy.externalConfigLanguage(swiss, "gsw"))
        assertEquals("de", TranscriptionLanguagePolicy.externalConfigLanguage(swiss, "de-CH"))
        assertEquals("de", TranscriptionLanguagePolicy.externalConfigLanguage(swiss, "de"))
        // The sentinels keep the record default (the import-time choice).
        assertEquals("de", TranscriptionLanguagePolicy.externalConfigLanguage(
            swiss, TranscriptionLanguagePolicy.PREF_AUTO))
    }

    @Test
    fun `a record declaring nothing lets the vocabulary alone decide`() {
        // (c): no declared languages: the strict fold coerces the pin or
        // answers detection; the lenient families pass it.
        assertEquals("it", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.WHISPER, emptyList()), "it"))
        assertEquals("", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.WHISPER, emptyList()), "gsw"))
        assertEquals("de", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.CANARY, emptyList()), "de"))
        assertEquals("en", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.CANARY, emptyList()), ""))
    }

    @Test
    fun `invalid record options never leave the LITERAL tables either`() {
        // An out-of-table option is the no-pin default: rule (a)/(c) still
        // reduces it onto the destination's vocabulary.
        assertEquals("", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.SENSE_VOICE, listOf("zh", "en"),
                options = mapOf("sensevoice.language" to "gsw")), ""))
        assertEquals("", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.WHISPER, listOf("en", "de"),
                options = mapOf("whisper.language" to "gsw")), ""))
    }

    @Test
    fun `the phone pin walks the same rule`() {
        // The phone pin is resolved by the caller (resolveRawPin): the
        // fold sees a concrete code and answers by the same rule 4.
        assertEquals("de", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.WHISPER, listOf("de")),
            TranscriptionLanguagePolicy.PREF_PHONE, phoneLanguage = "it"))
        assertEquals("it", TranscriptionLanguagePolicy.externalConfigLanguage(
            record(ModelFamily.WHISPER, listOf("de", "it")),
            TranscriptionLanguagePolicy.PREF_PHONE, phoneLanguage = "it-IT"))
    }

    // ---- Rule 9: the alias and Nynorsk spellings on the whisper table ----

    @Test
    fun `fil and jv land on the table's tl and jw, nn stays nn`() {
        val whisper = record(ModelFamily.WHISPER, emptyList())
        assertEquals("tl", TranscriptionLanguagePolicy.externalConfigLanguage(whisper, "fil"))
        assertEquals("tl", TranscriptionLanguagePolicy.externalConfigLanguage(whisper, "tl"))
        assertEquals("jw", TranscriptionLanguagePolicy.externalConfigLanguage(whisper, "jv"))
        assertEquals("jw", TranscriptionLanguagePolicy.externalConfigLanguage(whisper, "jw"))
        // Norwegian Nynorsk is a table code of its own: it passes as nn
        // (Bokmal nb reduces to no).
        assertEquals("nn", TranscriptionLanguagePolicy.externalConfigLanguage(whisper, "nn"))
        assertEquals("no", TranscriptionLanguagePolicy.externalConfigLanguage(whisper, "nb"))
        // B1-fix4 (review rule 8): the carrying spellings answer nn too, not
        // the macro no the base-literal tier used to pick while the table
        // offers BOTH codes.
        assertEquals("nn", TranscriptionLanguagePolicy.externalConfigLanguage(whisper, "nn-NO"))
        assertEquals("nn", TranscriptionLanguagePolicy.externalConfigLanguage(whisper, "no-Nynorsk"))
        // The Bokmal pair keeps its side of the split.
        assertEquals("no", TranscriptionLanguagePolicy.externalConfigLanguage(whisper, "nb-NO"))
        assertEquals("no", TranscriptionLanguagePolicy.externalConfigLanguage(whisper, "no-Bokmål"))
    }

    // ---- B1-fix4 (review rule 1): the LITERAL shipped-voice x pin table ----

    /** The review's 14-pin corpus. */
    private val tablePins = listOf(
        TranscriptionLanguagePolicy.PREF_AUTO,
        TranscriptionLanguagePolicy.PREF_SYSTEM,
        "",
        "it", "en", "de", "gsw", "de-CH",
        "pt", "pt-BR", "zh-Hans", "zh-TW", "nb", "mt")

    /** Every pin of the corpus answers [code]. */
    private fun allPins(code: String): Map<String, String> =
        tablePins.associateWith { code }

    @Test
    fun `every shipped voice answers the literal pin table`() {
        // LITERAL expectations, read off the review's rule 1 against the REAL
        // shipped records (never a fixture: the swiss-german list IS the
        // catalog's, and whisper-tiny's 94 alphabetical languages have no
        // explicit option, so their default is detection, not "af").
        val expected: Map<String, Map<String, String>> = mapOf(
            "whisper-tiny.json" to mapOf(
                TranscriptionLanguagePolicy.PREF_AUTO to "",
                TranscriptionLanguagePolicy.PREF_SYSTEM to "",
                "" to "",
                "it" to "it", "en" to "en", "de" to "de",
                "gsw" to "", "de-CH" to "de",
                "pt" to "pt", "pt-BR" to "pt",
                "zh-Hans" to "zh", "zh-TW" to "zh",
                "nb" to "no", "mt" to ""),
            "swiss-german.json" to allPins("de"),
            "german-whisper.json" to allPins("de"),
            "arabic.json" to allPins("ar"),
            "portuguese.json" to allPins("pt"),
            "turkish.json" to allPins("tr"),
            "hebrew.json" to allPins("he"),
            "finnish.json" to allPins("fi"),
            "french.json" to allPins("fr"),
            "sensevoice.json" to mapOf(
                TranscriptionLanguagePolicy.PREF_AUTO to "",
                TranscriptionLanguagePolicy.PREF_SYSTEM to "",
                "" to "",
                "it" to "", "en" to "en", "de" to "", "gsw" to "", "de-CH" to "",
                "pt" to "", "pt-BR" to "", "zh-Hans" to "zh", "zh-TW" to "zh",
                "nb" to "", "mt" to ""),
            "canary-english.json" to allPins("en"),
            "canary-french.json" to allPins("fr"),
            "canary-german.json" to allPins("de"),
            "canary-spanish.json" to allPins("es"),
            "finnish-canary-1b.json" to allPins("fi"),
            "dutch.json" to allPins("nl"),
        )
        val catalogDir = RepoFiles.resolve("src/main/assets/external-catalog")
        for ((fileName, rows) in expected) {
            val entry = ExternalModelEntryJson.parse(File(catalogDir, fileName).readText())
            val shipped = record(entry.family, entry.languages, entry.options)
            for ((pin, want) in rows) {
                assertEquals("$fileName pin='$pin'",
                    want, TranscriptionLanguagePolicy.externalConfigLanguage(shipped, pin))
            }
        }
    }

    // ---- The shipped catalog's own tables equal the literal sources ----

    @Test
    fun `the production whisper table equals the literal sherpa table`() {
        // The guard the reviewer asked for: 99 codes, no more, no fewer,
        // exactly the source's set (a future sherpa bump that changes the
        // table fails HERE first, naming the drift).
        assertEquals(sherpaWhisperCodes, Language.WHISPER_MULTILINGUAL)
        assertEquals(sherpaSenseVoiceCodes, Language.SENSE_VOICE)
    }

    // ---- The exhaustive property sweeps (kept from B1-fix2, re-based on
    // the rule-4 fold): every SHIPPED surface times every pin ----

    @Test
    fun `every bundled passLanguage variant resolves every pin into the LITERAL sherpa table`() {
        val entries = bundledCatalogEntriesForTest().filter { it.flags.passLanguage }
        assertTrue("the property needs the passLanguage entries", entries.isNotEmpty())
        for (entry in entries) {
            // TinyASR's typed pack gate owns its vocabulary (the RAW
            // resolution feeds the gate, never the engine): the property
            // there is coverage-or-refusal, asserted below.
            if (entry.id == BuiltInBackendIds.TINYASR) continue
            for (variant in entry.variants) {
                val known = entry.languagesFor(variant).toSet()
                if (known.isEmpty()) continue
                // B1-fix4 (review rule 9): assert against the LITERAL source
                // table, never the variant set the resolution was just
                // coerced into (that membership cannot fail).
                for (pin in pins) {
                    val value = TranscriptionLanguagePolicy.resolveForEntry(
                        entry, pin, knownLanguages = known)
                    assertTrue(
                        "${entry.id}/${variant.name} pin=$pin left sherpa's kLanguageCodes: '$value'",
                        value.isEmpty() || value in sherpaWhisperCodes)
                }
            }
        }
    }

    @Test
    fun `every tinyasr pack answers every pin with a pack code or a refusal naming the pin`() {
        val entry = bundledCatalogEntriesForTest().first { it.id == BuiltInBackendIds.TINYASR }
        for (variant in entry.variants) {
            val pack = entry.languagesFor(variant)
            for (pin in pins) {
                val used = TinyAsrLanguageChoice.choose(
                    pinned = pin, packLanguages = pack,
                    detectedEveryLanguage = null, detectedAmongInstalled = null,
                    installedLanguages = pack)
                when (used) {
                    // The pack list is the INPUT here (literal fixture data),
                    // so the invariant is real: a used code must be servable.
                    is TinyAsrLanguageChoice.Decision.Use -> assertTrue(
                        "${variant.name} pin=$pin chose an outside code: ${used.language}",
                        used.language in pack)
                    // B1-fix4 (review rule 9): the old branch asserted
                    // non-coverage through isCovered, the same engineCodeFor
                    // the chooser walks (circular); the honest observable is
                    // the refusal NAMING the pin it refuses.
                    is TinyAsrLanguageChoice.Decision.NotAvailable -> assertEquals(
                        "${variant.name} pin=$pin refusal must name the pin",
                        pin.trim(), used.language)
                }
            }
        }
    }
}
