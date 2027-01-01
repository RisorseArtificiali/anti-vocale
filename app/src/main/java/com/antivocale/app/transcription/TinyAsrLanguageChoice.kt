package com.antivocale.app.transcription

import com.antivocale.app.util.LanguageTags

/**
 * TASK-1409: the ONE pure decision of which language a TinyASR
 * recognition runs in, per the measured design on the task notes
 * (tinylid scored on 815 FLEURS clips, 2026-12-31):
 *
 *  1. An explicit pin always wins; tinylid does not run. A pin the
 *     installed pack does not cover is the typed [NotAvailable] error,
 *     not a silent fallback (a wrong language looks like silence to
 *     this engine).
 *  2. Auto: tinylid runs over EVERY language it knows (not only the
 *     installed pack's). When the likeliest is one of the pack's, it is
 *     used.
 *  3. When the likeliest is NOT in the pack and its probability is at
 *     least [CONFIDENT_PROBABILITY], transcription is refused with the
 *     heard language in the typed error (the orchestrator offers the
 *     covering pack's download when only a non-installed one covers it).
 *  4. TASK-1409 B1-fix (review rule 3): below the threshold, the choice
 *     is made among the languages of EVERY INSTALLED pack. A verdict the
 *     loaded pack covers is used; one ANOTHER installed pack covers is
 *     the switchable [NotAvailable] refusal (the pack switch serves it);
 *     anything else (no speech, detection unavailable) keeps the loaded
 *     pack's first language in engine order as the deterministic
 *     fallback, and the empty-transcript message owns the wrong-language
 *     case downstream.
 *
 * Pure Kotlin (no Android imports) so every rule is JVM-testable; the
 * backend owns running tinylid and translating [NotAvailable] into the
 * localized typed error.
 */
object TinyAsrLanguageChoice {

    /**
     * The probability from which a detected non-pack language refuses
     * the run. The starting value from CLEAN read speech (99.4 to 99.6
     * percent right at 0.7 on the whole clip); TASK-1410 re-checks it
     * on noisy phone clips.
     */
    const val CONFIDENT_PROBABILITY = 0.7f

    /** One tinylid verdict: the detected code ("" = no speech / none of
     * the candidates) with its probability among the candidates. */
    data class Verdict(val language: String, val probability: Float)

    /** The outcome: use a language, or refuse with the one heard/asked
     * for and the pack's coverage (the typed error's payload). */
    sealed interface Decision {
        /** The engine code to recognize in (always one of the pack's). */
        data class Use(val language: String) : Decision

        /**
         * The language that cannot be served: the heard language (auto,
         * probability at least the threshold) or the user's pin. The
         * pack's languages ride along for the message.
         *
         * TASK-1409 B1-fix2 (review rule 3): [belowThresholdVerdict]
         * marks the ONE arm whose remedy is a pack switch born from a
         * below-threshold verdict (another INSTALLED pack covers the
         * heard language): only that arm's failed switch may return to
         * the previous pack and decode its default. A pin or a confident
         * hearing keeps its honest failure (decoding a certainly-wrong
         * language is worse than failing).
         */
        data class NotAvailable(
            val language: String,
            val packLanguages: List<String>,
            val belowThresholdVerdict: Boolean = false,
        ) : Decision
    }

    /**
     * Whether [code] sits inside [packLanguages]' coverage (case-free, the
     * trim the pin arm applies). TASK-1409 A2 (simplify): the ONE membership
     * rule; the fast-arm eligibility gate and the loader's refusal helper
     * ask here, so a normalization added to one site cannot miss the others.
     *
     * TASK-1409 B1: a shared BASE language covers too. The 38 packs declare
     * script and dialect codes the engine echoes ("zh-Hans", "no-Bokmål",
     * "sr_latn", "ja-Kana"), while a user's pin and the phone-language
     * resolution can carry the bare language; an exact code or a shared
     * base both count. TASK-1409 B1-fix (review rule 6): the base is the
     * ONE comparison base ([LanguageTags.comparisonBase]), so the Norwegian
     * macro pair and the iw/he, in/id legacy aliases cover too. Declared
     * residual: a code whose base spelling differs entirely (an ISO 639-3
     * echo) still misses; the typed refusal then names the pack honestly.
     */
    fun isCovered(code: String, packLanguages: List<String>): Boolean =
        // One pass, hoisted (the /simplify round): exact or shared base.
        engineCodeFor(code, packLanguages) != null

    /**
     * The ENGINE's code for a wanted language: the exact code first, else
     * the first declared code sharing its comparison base (engine order).
     * [beginTranscription] needs a code of [isCovered]'s pack list, never
     * the caller's spelling. The exact-then-base ladder is the ONE
     * [TranscriptionLanguagePolicy.coercePin] every pin-coercion site
     * rides (the /simplify round collapsed the second copy here); a List's
     * toSet keeps iteration order, so "first in engine order" holds.
     *
     * Declared residual: a BARE base code whose pack declares both scripts
     * picks the FIRST in engine order (pin "zh" -> "zh-Hans" in the zh
     * pack); the B1-fix picker offers exactly these base codes, and the
     * rule is declared here as the fixed mapping for them.
     */
    internal fun engineCodeFor(code: String, packLanguages: List<String>): String? =
        TranscriptionLanguagePolicy.coercePin(code, packLanguages.toSet())

    /**
     * TASK-1409 B1-fix2 (/simplify round): the deterministic default of a
     * pack (engine order), the ONE rule both the no-speech fallback below
     * and the orchestrator's failed-switch return read, so the two cannot
     * drift.
     */
    fun deterministicDefault(packLanguages: List<String>): String? =
        packLanguages.firstOrNull()

    fun choose(
        pinned: String?,
        packLanguages: List<String>,
        detectedEveryLanguage: Verdict?,
        /**
         * TASK-1409 B1-fix (review rule 3): the verdict of the detection
         * run among EVERY INSTALLED pack's languages (not only the loaded
         * pack's): below the confidence threshold the choice is made among
         * all of them, so a language another installed pack covers becomes
         * the typed refusal the orchestrator's pack switch serves, instead
         * of a wrong-language decode inside the loaded pack.
         */
        detectedAmongInstalled: Verdict?,
        /** The union of every installed pack's languages (raw codes). */
        installedLanguages: List<String>,
        /**
         * TASK-1409 B2-fix2 (rule A): the languages of the installed packs
         * the store SET ASIDE (the engine closed the app on them). A
         * below-threshold verdict this set covers is the SWITCHABLE
         * refusal too, never the deterministic default: without it the
         * heard language fell to the loaded pack's first code and Italian
         * decoded as Greek with a SUCCESS, the exact outcome the refusal
         * exists to prevent (the pack-switch owner turns the refusal into
         * the typed set-aside error the funnel reruns on).
         */
        setAsideLanguages: Set<String> = emptySet(),
    ): Decision {
        if (packLanguages.isEmpty()) {
            // Unreachable for a real pack (the engine names at least the
            // requested one); the defensive arm keeps the function total.
            return Decision.NotAvailable(pinned.orEmpty(), packLanguages)
        }
        fun inPack(code: String): String? = engineCodeFor(code, packLanguages)
        if (!pinned.isNullOrBlank()) {
            val engineCode = inPack(pinned.trim())
            // The payload is the installed union, the same vocabulary every
            // refusal arm names (code-review N1, B1-fix round); the pinned
            // call path passes the pack itself as the union, so its
            // defense-in-depth verdict names the loaded pack as before.
            return if (engineCode != null) Decision.Use(engineCode)
            else Decision.NotAvailable(pinned.trim(), installedLanguages)
        }
        if (detectedEveryLanguage != null && detectedEveryLanguage.language.isNotBlank()) {
            val heard = inPack(detectedEveryLanguage.language)
            if (heard != null) return Decision.Use(heard)
            if (detectedEveryLanguage.probability >= CONFIDENT_PROBABILITY) {
                // Code-review N1 (B1-fix round): the SAME installed union the
                // below-threshold refusal carries, so one refusal class names
                // one servable set in its message.
                return Decision.NotAvailable(detectedEveryLanguage.language, installedLanguages)
            }
        }
        if (detectedAmongInstalled != null && detectedAmongInstalled.language.isNotBlank()) {
            val heard = detectedAmongInstalled.language
            inPack(heard)?.let { return Decision.Use(it) }
            // Not in the loaded pack but covered by another INSTALLED pack:
            // the switchable refusal (the payload is the installed union,
            // review rule 7b, so the message names every servable language).
            // TASK-1409 B1-fix2 (review rule 3, declared): this arm applies
            // NO probability gate, by construction rather than by omission:
            // it only runs BELOW [CONFIDENT_PROBABILITY] (a confident
            // every-language verdict already refused above), so the
            // threshold governing this choice is exactly "any non-blank
            // verdict among the installed languages". A wrong guess here
            // costs one pack switch that decodes in the covering pack, not
            // a wrong-language decode in the loaded one.
            if (isCovered(heard, installedLanguages)) {
                return Decision.NotAvailable(heard, installedLanguages,
                    belowThresholdVerdict = true)
            }
            // TASK-1409 B2-fix2 (rule A): covered only by a pack the
            // store set aside. The refusal is the same switchable shape:
            // the orchestrator's switch resolves the set-aside verdict
            // and the funnel reruns the note on a covering engine,
            // instead of the deterministic default decoding the note in
            // the loaded pack's first language.
            if (setAsideLanguages.isNotEmpty() && isCovered(heard, setAsideLanguages.toList())) {
                return Decision.NotAvailable(heard, installedLanguages,
                    belowThresholdVerdict = true)
            }
        }
        // No speech, an unconfident verdict, or detection unavailable:
        // the pack's own deterministic default, the honest fallback for an
        // engine that never guesses.
        return Decision.Use(deterministicDefault(packLanguages)!!)
    }
}
