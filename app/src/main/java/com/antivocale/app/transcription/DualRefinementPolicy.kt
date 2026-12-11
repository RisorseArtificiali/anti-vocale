package com.antivocale.app.transcription

/**
 * GH #43 (design D3): the one eligibility gate for two-pass transcription
 * (fast streaming first pass + accurate refinement). Pure over its cheap
 * conditions on purpose: the call site supplies resolved facts (the fast
 * arm lazily), so a duration or calibration-based threshold can be added
 * after the device trial without touching call sites.
 *
 * All conditions must hold; otherwise the request runs single-model exactly
 * as today. The gate returns the chosen fast backend id so the caller never
 * re-derives it.
 */
object DualRefinementPolicy {

    /** Sentinel carried through onSuccess's refinementOutcome when the first
     *  pass shipped unrefined (F4/F5); any other value is the fast model's
     *  display name. */
    const val NOT_REFINED = "not_refined"

    /** Stable skip tokens recorded in ProcessingContext.refinementSkipReason. */
    const val SKIP_FAST_LOAD_FAILED = "fast_load_failed"
    const val SKIP_FAST_BLANK = "fast_blank"

    /** TASK-584 review: phase 1 attempted but its machinery threw; the run
     * degraded to single-model with the attempt recorded. */
    const val SKIP_FAST_MACHINERY_FAILED = "fast_machinery_failed"
    const val SKIP_REFINE_LOAD_FAILED = "refine_load_failed"
    const val SKIP_REFINE_INFERENCE_FAILED = "refine_inference_failed"

    /** TASK-579: phase 2 completed but its text is a repetition loop
     *  (RepetitionLoopDetector); the first pass is delivered instead. */
    const val SKIP_REFINE_LOOP = "refine_loop_detected"

    /** TASK-581 (review F6): phase 2 delivered a non-blank short collapse over a good first pass. */
    const val SKIP_REFINE_COLLAPSED = "refine_short_collapse"

    /**
     * TASK-1148: every REFINE-phase skip token, the canonical set the
     * History caption mapping must cover exhaustively (the FAST tokens are
     * deliberately absent: they describe a degradation to single-model
     * where the delivered text IS the credited model's, so no honesty gap
     * exists to caption). The caption-contract test asserts equality with
     * this set, so a new REFINE token fails the test mechanically instead
     * of rendering silently.
     */
    val REFINE_SKIP_TOKENS = setOf(
        SKIP_REFINE_LOAD_FAILED, SKIP_REFINE_INFERENCE_FAILED,
        SKIP_REFINE_LOOP, SKIP_REFINE_COLLAPSED,
    )

    /**
     * TASK-584: the paired skip verdict (token + its loop metrics when the
     * token IS a loop token). Loop-exclusivity is structural here: the
     * metrics ride ONLY the loop constructors, so no consumer-side whitelist
     * can drift.
     */
    data class SkipOutcome internal constructor(
        val token: String,
        val loopMetrics: String? = null,
    ) {
        companion object {
            /** Any token without detector values. */
            fun plain(token: String) = SkipOutcome(token)

            /** THE only way metrics enter: a loop-token verdict. */
            fun loopOutcome(token: String, metrics: String): SkipOutcome {
                require(token == SKIP_FAST_LOOP || token == SKIP_REFINE_LOOP) {
                    "loop metrics ride only loop tokens: $token"
                }
                return SkipOutcome(token, metrics)
            }
        }
    }

    /** TASK-579 (AC2): the fast first pass itself looped; the run degrades
     *  to single-model exactly like a fast load failure. */
    const val SKIP_FAST_LOOP = "fast_loop_detected"

    /**
     * @param requestType the request's type token ("audio" qualifies; text,
     *   subtitle, and LLM requests never do).
     * @param backendOverride an explicit model override (retranscribe) is a
     *   deliberate single-model choice and disqualifies.
     * @param refinementEnabled the user toggle (default off).
     * @param selectedBackendId the user's selected backend (the accurate side).
     * @param fastArm the FAST side supplier, LAZY (TASK-932 review: its
     *   resolution walks every candidate's model dir on disk, so it runs
     *   only after every cheap condition and the offload exclusion below
     *   passed; TASK-932: the installed streaming entry, else the smallest
     *   installed catalog entry BESIDES the accurate side). Null when
     *   nothing qualifies.
     */
    suspend fun fastBackendFor(
        requestType: String,
        backendOverride: String?,
        refinementEnabled: Boolean,
        selectedBackendId: String,
        fastArm: suspend () -> String?,
        /** TASK-740 (GH #127): the pinned refinement model; the accurate
         *  side is THIS when set, the selected backend otherwise. */
        refineOverride: String? = null,
    ): String? {
        if (requestType != "audio") return null
        if (!backendOverride.isNullOrEmpty()) return null
        if (!refinementEnabled) return null
        // TASK-740: ONE notion of "the accurate side" - the pin when set,
        // the selected backend otherwise - feeds BOTH the offload exclusion
        // below and the degenerate check after the arm resolves (a pinned
        // remote backend must be excluded exactly like a selected one, or
        // a local first pass would mask server-side failures behind local
        // text).
        val accurate = refineOverride ?: selectedBackendId
        // TASK-681: an offload run takes no local first pass. The remote arm
        // exists for files the phone should not decode at all; a local
        // streaming preview would duplicate exactly that work, and the F4/F5
        // first-pass fallback would mask server-side failures behind local
        // text, the opposite of the honest-timeout contract. Checked BEFORE
        // the arm resolves so an offload request never pays the disk probe.
        if (accurate == RemoteOmnivoiceBackend.BACKEND_ID) return null
        val fast = fastArm() ?: return null
        if (fast == accurate) return null
        return fast
    }
}
