package com.antivocale.app.transcription

import com.antivocale.app.data.catalog.CatalogEntry
import com.antivocale.app.util.LanguageTags

/**
 * TASK-1409 B1-fix2 (review rule 1): what a DESTINATION engine does with a
 * language code it does not know, read on the pinned sherpa-onnx source
 * (commit 4d40f91e, v2.0.4). ONE owner for "which language code can reach
 * an engine": every destination declares one of these, and the pin
 * coercion, the config fold and the residency comparison all read the same
 * declaration.
 */
sealed interface DestinationVocabulary {

    /**
     * The engine EXITS THE PROCESS on a code outside [codes] (sherpa's
     * Whisper greedy decoder looks its configured language up in lang2id
     * and calls SHERPA_ONNX_EXIT(-1) on a miss): the FINAL config value
     * must be blank (detection) or belong to [codes], whatever source
     * proposed it.
     */
    data class Strict(val codes: Set<String>) : DestinationVocabulary

    /**
     * The engine only LOGS and degrades on an unknown code (sherpa's
     * canary falls back to "en"): a pin that matches a declared language
     * carries as its BASE code (the canary language tokens are two-letter
     * <|xx|> only, ParseCanaryLang at the pinned source; a regional
     * spelling degrades to en inside the engine), and the record's own
     * defaults stand otherwise.
     */
    data object Lenient : DestinationVocabulary

    /** The engine never reads the language: the pin is a silent lie. */
    data object None : DestinationVocabulary
}

/**
 * Maps the saved transcription-language preference to the language string a
 * backend receives, and derives the language codes the Settings picker offers
 * for the active backend.
 *
 * The preference has two sentinels: "system" (the untouched default) and
 * "auto" (an explicit choice). TASK-457 removed the app-locale pinning the
 * "system" default used to carry (a silent pin is a translation trap on
 * wrong-language audio, GH #84), so both sentinels now mean the same:
 * model-side detection. "system" survives only as the stored default so
 * existing installs keep resolving without a preference migration.
 * A concrete code is pinned and passes through. Single-language variants are
 * NOT resolved here: [SherpaBackend.forcedLanguage] forces them (Whisper
 * Distil-IT → "it") AFTER this mapping, so it keeps winning over anything
 * this policy resolves.
 *
 * TASK-1409 B1-fix (review rule 1b): the pin is ONE global preference that
 * survives engine changes, and a native engine validates it literally
 * (sherpa-onnx's Whisper decoder exits the process on a language outside
 * its lang2id table). A concrete pin the DESTINATION engine does not know
 * is therefore coerced through [coercePin] on every entry-resolved arm:
 * exact code, then the comparison base, otherwise detection. Never an
 * unknown code reaches a native engine.
 *
 * Pure Kotlin, no Android imports, so every mapping is JVM-testable
 * (AudioDurationPolicy pattern).
 */
object TranscriptionLanguagePolicy {

    /** Preference sentinel: the untouched default; behaves exactly like [PREF_AUTO]. */
    const val PREF_SYSTEM = "system"

    /** Preference sentinel: explicit model-side auto-detection. */
    const val PREF_AUTO = "auto"

    /**
     * TASK-547: pin to the phone's locale language. The pre-1.12 behavior
     * restored as an explicit choice: no install changes its default; users
     * whose phone matches their speech get the old reliability back by
     * picking this. Resolves through the same offline/stream mappings, with
     * the locale code injected by the caller (the policy stays pure Kotlin).
     */
    const val PREF_PHONE = "phone"

    /**
     * Both sentinels and a blank legacy value mean "no pin" (model-side
     * detection). The ONE owner of the sentinel set (B1-fix4: the
     * orchestrator's raw-pin resolution rides it too, so a future sentinel
     * cannot leave a re-spelled copy behind).
     */
    internal fun isAutoDetect(preference: String): Boolean =
        preference == PREF_AUTO || preference == PREF_SYSTEM || preference.isBlank()

    /**
     * TASK-1409 B1-fix (review rule 1b), rewritten B1-fix2 (review rule 1):
     * the ONE comparison ladder every pin-coercion site walks against the
     * DESTINATION's authoritative vocabulary. Tiers, in order: the exact
     * code; the script or region affinity ([LanguageTags.variantAffinity]:
     * a pin carrying TW/HK lands on the pack's Hant code, nn on
     * no-Nynorsk, sr-Latn on sr_latn, when the pack offers the variant);
     * the comparison base as a LITERAL offered code (a Bokmal phone, nb,
     * resolves to "no" even when an earlier offered code shares the base);
     * then the first offered code sharing the base. The answer always
     * belongs to the offered vocabulary; null = the engine does not know
     * the language, detection applies.
     */
    fun coercePin(preference: String, offered: Set<String>): String? {
        val trimmed = preference.trim()
        if (trimmed.isEmpty()) return null
        offered.firstOrNull { it.equals(trimmed, ignoreCase = true) }?.let { return it }
        offered.firstOrNull { LanguageTags.variantAffinity(trimmed, it) }?.let { return it }
        val base = LanguageTags.comparisonBase(trimmed)
        offered.firstOrNull { it.equals(base, ignoreCase = true) }?.let { return it }
        return offered.firstOrNull { LanguageTags.comparisonBase(it) == base }
    }

    /**
     * Offline passLanguage entries (Whisper): no pin maps to "" (model-side
     * detection); a pinned code passes through; "phone" resolves to the
     * caller-supplied locale code ("" when the locale is unreadable, so the
     * model falls back to detection).
     */
    fun resolveOffline(preference: String, phoneLanguage: String? = null): String = when {
        isAutoDetect(preference) -> ""
        preference == PREF_PHONE -> phoneLanguage ?: ""
        else -> preference
    }

    /**
     * Online languageOption entries (Nemotron): no pin maps to "auto" (the
     * per-stream auto-detect option), a concrete code passes; "phone"
     * resolves to the locale code (auto when unreadable).
     */
    fun resolveStream(preference: String, phoneLanguage: String? = null): String = when {
        isAutoDetect(preference) -> PREF_AUTO
        preference == PREF_PHONE -> phoneLanguage ?: PREF_AUTO
        else -> preference
    }

    /**
     * The per-entry language wiring, shared by every config-builder site (the
     * orchestrator load path and the Model benchmark, so the benchmark always
     * measures what transcription would actually run with): languageOption
     * (online Nemotron) resolves per-stream, passLanguage (offline Whisper)
     * resolves the offline mapping, everything else gets "".
     * [phoneLanguage] carries the device locale for the PREF_PHONE sentinel
     * (null means the locale was unreadable; detection applies).
     *
     * TASK-1409 B1-fix: [knownLanguages] is the vocabulary the DESTINATION
     * engine validates the pin against (the loaded variant's catalog
     * languages for a catalog entry); a concrete resolution outside it is
     * coerced to detection ("" offline, "auto" per-stream), never passed
     * raw to the engine. REQUIRED, no default: a caller that cannot name
     * the vocabulary must not silently reintroduce the pass-through.
     */
    fun resolveForEntry(
        entry: CatalogEntry,
        preference: String,
        phoneLanguage: String? = null,
        knownLanguages: Set<String>,
    ): String {
        val resolved = when {
            entry.flags.languageOption -> resolveStream(preference, phoneLanguage)
            entry.flags.passLanguage -> resolveOffline(preference, phoneLanguage)
            else -> return ""
        }
        if (resolved.isBlank() || resolved == PREF_AUTO) return resolved
        val coerced = coercePin(resolved, knownLanguages) ?: return when {
            entry.flags.languageOption -> PREF_AUTO
            else -> ""
        }
        return coerced
    }

    /**
     * Whether a catalog entry's decode reads the language at all: the same
     * flag axis [resolveForEntry] dispatches on. An entry with neither flag
     * (Parakeet, Qwen3-ASR, GigaAM, Gemma) always resolves "", so a pin
     * recorded against it would claim a conditioning that never happened
     * (TASK-1230: the History chip's honesty rule).
     */
    fun conditionsOnLanguage(entry: CatalogEntry): Boolean =
        entry.flags.languageOption || entry.flags.passLanguage

    /**
     * Whether an EXTERNAL record's decode reads the language: its family's
     * capability (Whisper, SenseVoice, Canary do; Transducer, including
     * streaming zipformer, and CTC do not). The one rule [externalOverride]
     * and [offeredLanguagesForExternal] gate on since TASK-462, factored
     * here so the pin rule shares it (TASK-1230).
     */
    fun conditionsOnLanguage(record: com.antivocale.app.data.ExternalModelRecord): Boolean =
        ModelFamilySupport.forFamily(record.family).languageCapable

    /**
     * TASK-458: the language codes the ACTIVE backend conditions on, driving
     * the Settings picker (GH #78). Dispatch mirrors [resolveForEntry]'s axis
     * (the catalog flags), not backend ids, so a future entry carrying either
     * flag is picked up without another branch here. passLanguage (Whisper)
     * offers the INSTALLED variant's catalog languages, derived from the saved
     * model path's directory name the same way the load path resolves the
     * variant (unknown directory names and a missing path fall back to the
     * default variant; a variant without its own list falls back to the
     * entry-level list). languageOption (Nemotron) offers the entry's own
     * languages (its prompt-dictionary set). Everything else (Parakeet,
     * Qwen3-ASR, GigaAM, Gemma, external imports, no backend) does not
     * condition on language: the empty set, which the UI renders as a
     * disabled section.
     */
    fun offeredLanguages(modelPath: String?, entry: CatalogEntry?): Set<String> = when {
        entry == null -> emptySet()
        entry.flags.languageOption -> entry.languagesFor(entry.defaultVariant).toSet()
        entry.flags.passLanguage -> {
            entry.languagesFor(entry.variantForSavedPath(modelPath)).toSet()
        }
        else -> emptySet()
    }

    /**
     * TASK-462: the override an EXTERNAL config consumes: the resolved PIN
     * (sentinels and "" mean detection; "phone" resolves through the device
     * locale; a concrete pin passes ONLY when the record's family
     * conditions on language, else "" as ever). TASK-1409 B1-fix2 (review
     * rule 1): this is the pin resolution and NOTHING more. The record's
     * declared languages are import metadata, not the model's language
     * map (the shipped swiss-german entry declares gsw and de-CH, and a
     * record-spelled pin reached sherpa's exit); the DESTINATION's own
     * [DestinationVocabulary] owns the fold, through
     * [externalConfigLanguage] at the residency side and
     * [com.antivocale.app.transcription.ModelFamilySupport.finalConfigLanguage]
     * at the config side.
     */
    fun externalOverride(
        record: com.antivocale.app.data.ExternalModelRecord,
        preference: String,
        phoneLanguage: String? = null,
    ): String {
        if (!conditionsOnLanguage(record)) return ""
        // Review: ALL sentinels mean detection (the untouched default is
        // "system", and PREF_PHONE resolves through the device locale
        // like the built-in arms; an unreadable locale detects too).
        if (isAutoDetect(preference) && preference != PREF_PHONE) return ""
        return if (preference == PREF_PHONE) {
            phoneLanguage?.takeIf { it.isNotBlank() } ?: ""
        } else {
            preference
        }
    }

    /**
     * TASK-1409 B1-fix2 (review rule 1), widened B1-fix3 (rule 4): the
     * FINAL language an EXTERNAL load configures, the one value the
     * residency comparison's expected side, the load path, the History
     * chip and the backend's [TranscriptionBackend.getConfiguredLanguage]
     * all speak: the pin resolution folded through the destination
     * family's own vocabulary AND the record's declared languages (a pin
     * the record cannot serve keeps the record default; a matching pin
     * carries; a declared code the vocabulary lacks falls back to the
     * default). ONE function per side of the comparison (the German
     * whisper with a global it pin used to answer "de" on one side and
     * "auto" on the other, reloading on every note).
     */
    fun externalConfigLanguage(
        record: com.antivocale.app.data.ExternalModelRecord,
        preference: String,
        phoneLanguage: String? = null,
    ): String = ModelFamilySupport.forFamily(record.family).finalConfigLanguage(
        record, externalOverride(record, preference, phoneLanguage))

    /**
     * TASK-1409 B1-fix4 (review rule 3): the final language ONLY when the
     * user's pin drove the fold (the family's
     * [ModelFamilySupport.appliedPinLanguage] through the same
     * [externalOverride] resolution [externalConfigLanguage] folds);
     * null when the record's own default or detection answered. The
     * History row records this value or "auto": a german-whisper run in
     * automatic must not carry a German pin the "Identify speakers"
     * re-run would force over foreign audio.
     */
    fun externalAppliedPinLanguage(
        record: com.antivocale.app.data.ExternalModelRecord,
        preference: String,
        phoneLanguage: String? = null,
    ): String? = ModelFamilySupport.forFamily(record.family).appliedPinLanguage(
        record, externalOverride(record, preference, phoneLanguage))

    /**
     * TASK-462: the codes an EXTERNAL record conditions on: its own languages
     * list when the family can consume one (Whisper forced decoding,
     * SenseVoice, Canary), else the empty set (the disabled card, truthful).
     *
     * TASK-1409 B1-fix2 declared residual: this list is IMPORT METADATA (the
     * reviewer's rule keeps it as the picker's suggestion), not the strict
     * family's engine table, so a whisper record may offer a code (gsw) the
     * engine fold retires to the record default at load time (B1-fix3 rule
     * 4: never to detection while the record names a working language).
     */
    fun offeredLanguagesForExternal(record: com.antivocale.app.data.ExternalModelRecord): Set<String> =
        if (conditionsOnLanguage(record)) record.languages.toSet()
        else emptySet()

    /**
     * TASK-458: how the picker renders the stored preference against the
     * offered set. A concrete pin the active model does not support is KEPT
     * (no destructive preference writes) and shown with a note; the dropdown
     * stays usable so the user can move to a supported language or Auto.
     */
    enum class PinState { NOT_PINNED, SUPPORTED_PIN, UNSUPPORTED_PIN }

    fun pinState(
        preference: String,
        offered: Set<String>,
        phoneLanguage: String? = null,
    ): PinState {
        // TASK-547 review fix (round 2): pre-resolve the phone pin so it
        // walks the same arms as a concrete pin (one copy of the matching
        // rules). An unreadable locale is no pin (detection applies at
        // request time); a resolved code the model does not offer shows the
        // unsupported note (distil-it with an English phone must not promise
        // a pin SherpaBackend.forcedLanguage silently overrides).
        val resolved = if (preference == PREF_PHONE) phoneLanguage.orEmpty() else preference
        // TASK-1409 B1-fix (review rule 6): the ONE comparator. A pin whose
        // comparison base matches an offered code is supported (zh against
        // a zh-Hans offering, a Norwegian phone against no-Bokmål), so the
        // note never contradicts the load path's base-language coverage.
        return when {
            isAutoDetect(preference) || resolved.isBlank() -> PinState.NOT_PINNED
            offered.any { LanguageTags.sameLanguage(resolved, it) } -> PinState.SUPPORTED_PIN
            else -> PinState.UNSUPPORTED_PIN
        }
    }
}
