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
 *     heard language in the typed error (tranche B will offer that
 *     pack's download).
 *  4. Below the threshold, the choice is made again among the pack's
 *     languages only; when that also yields no language (no speech, or
 *     detection unavailable), the pack's first language in engine order
 *     is the deterministic fallback and the empty-transcript message
 *     owns the wrong-language case downstream.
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
         */
        data class NotAvailable(val language: String, val packLanguages: List<String>) : Decision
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
     * base (the part before the first "-" or "_") both count. Declared
     * residual: a code whose base spelling differs entirely (an ISO 639-3
     * echo) still misses; the typed refusal then names the pack honestly.
     */
    fun isCovered(code: String, packLanguages: List<String>): Boolean =
        // One pass, hoisted (the /simplify round): exact or shared base.
        engineCodeFor(code, packLanguages) != null

    /**
     * The ENGINE's code for a wanted language: the exact code first, else
     * the first declared code sharing its base language (engine order).
     * [beginTranscription] needs a code of [isCovered]'s pack list, never
     * the caller's spelling. The base derivation is the ONE shared
     * normalization [LanguageTags.primarySubtag] (the ignoreCase compares
     * make its lowercase identical for every verdict).
     *
     * Declared residual: a BARE base code whose pack declares both scripts
     * picks the FIRST in engine order (pin "zh" -> "zh-Hans" in the zh
     * pack). The picker offers the full engine codes, so a bare code
     * arrives only through the phone-language resolution; a script-aware
     * bare-code picker would need the locale's script, its own follow-up.
     */
    internal fun engineCodeFor(code: String, packLanguages: List<String>): String? {
        val trimmed = code.trim()
        val base = LanguageTags.primarySubtag(trimmed)
        return packLanguages.firstOrNull { it.equals(trimmed, ignoreCase = true) }
            ?: packLanguages.firstOrNull {
                LanguageTags.primarySubtag(it).equals(base, ignoreCase = true)
            }
    }

    fun choose(
        pinned: String?,
        packLanguages: List<String>,
        detectedEveryLanguage: Verdict?,
        detectedAmongPack: Verdict?,
    ): Decision {
        if (packLanguages.isEmpty()) {
            // Unreachable for a real pack (the engine names at least the
            // requested one); the defensive arm keeps the function total.
            return Decision.NotAvailable(pinned.orEmpty(), packLanguages)
        }
        fun inPack(code: String): String? = engineCodeFor(code, packLanguages)
        if (!pinned.isNullOrBlank()) {
            val engineCode = inPack(pinned.trim())
            return if (engineCode != null) Decision.Use(engineCode)
            else Decision.NotAvailable(pinned.trim(), packLanguages)
        }
        if (detectedEveryLanguage != null && detectedEveryLanguage.language.isNotBlank()) {
            val heard = inPack(detectedEveryLanguage.language)
            if (heard != null) return Decision.Use(heard)
            if (detectedEveryLanguage.probability >= CONFIDENT_PROBABILITY) {
                return Decision.NotAvailable(detectedEveryLanguage.language, packLanguages)
            }
        }
        if (detectedAmongPack != null && detectedAmongPack.language.isNotBlank()) {
            inPack(detectedAmongPack.language)?.let { return Decision.Use(it) }
        }
        // No speech, an unconfident verdict, or detection unavailable:
        // the pack's own first language (engine order), the honest
        // deterministic default for an engine that never guesses.
        return Decision.Use(packLanguages.first())
    }
}
