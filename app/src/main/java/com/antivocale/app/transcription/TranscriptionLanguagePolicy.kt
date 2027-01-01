package com.antivocale.app.transcription

import com.antivocale.app.data.catalog.CatalogEntry
import com.antivocale.app.util.LanguageTags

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

    /** Both sentinels and a blank legacy value mean "no pin" (model-side detection). */
    private fun isAutoDetect(preference: String): Boolean =
        preference == PREF_AUTO || preference == PREF_SYSTEM || preference.isBlank()

    /**
     * TASK-1409 B1-fix (review rule 1b): the coercion a concrete pin walks
     * against the destination engine's vocabulary. The exact code first,
     * then the offered code sharing the comparison base (a pin spelled the
     * way another engine declares it, "zh-Hans" against a bare "zh");
     * null = the engine does not know the language, detection applies.
     */
    fun coercePin(preference: String, offered: Set<String>): String? {
        val trimmed = preference.trim()
        if (trimmed.isEmpty()) return null
        return offered.firstOrNull { it.equals(trimmed, ignoreCase = true) }
            ?: offered.firstOrNull { LanguageTags.sameLanguage(it, trimmed) }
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
     * TASK-462: the override an EXTERNAL config consumes. The sentinels and
     * "" (auto/phone-unreadable) mean detection: "" (the family defaults
     * apply); a concrete pin passes through ONLY when the record's family
     * conditions on language (a pin on a transducer would be a silent lie,
     * the exact class the empty-set picker rule exists to prevent).
     *
     * TASK-1409 B1-fix (review rule 1b): a concrete pin is coerced against
     * the RECORD's declared languages (an external Whisper build validates
     * the config language against the same sherpa lang2id table the
     * built-in one does): exact code, then the comparison base, else
     * detection. Never an unknown code to a native engine.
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
        val resolved = if (preference == PREF_PHONE) {
            phoneLanguage?.takeIf { it.isNotBlank() } ?: ""
        } else {
            preference
        }
        if (resolved.isBlank()) return ""
        return coercePin(resolved, record.languages.toSet()) ?: ""
    }

    /**
     * TASK-462: the codes an EXTERNAL record conditions on: its own languages
     * list when the family can consume one (Whisper forced decoding,
     * SenseVoice, Canary), else the empty set (the disabled card, truthful).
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
