package com.antivocale.app.transcription.diarization

/**
 * TASK-1095: the user-facing diarization sensitivity step, layered onto the
 * windowed pass's [WindowedDiarizationParams]. NEVER a clustering-threshold
 * raise: the only knob family the 2026-11-30 device calibration allows is
 * the absorb/merge set below, and no step may push [WindowedDiarizationParams.stage2MaxDistance]
 * above its shipped value of 0.22 (0.25, the pre-recalibration incident
 * value, fused both voices of the 2-voice interview on the RMX3853; the
 * bound is absolute). BALANCED layers nothing: it
 * reproduces the shipped defaults exactly, pinned by test. CONSERVATIVE
 * keeps fewer, more confident speakers; AGGRESSIVE lets more distinct
 * voices survive. The whole-file arm reads the same preference but moves
 * no knob: sherpa's native clustering exposes no absorb or second-stage
 * analog, and its threshold IS the clustering gate this mapping forbids
 * touching, so there the step only reaches the row's stats summary.
 */
enum class SpeakerSensitivity {
    CONSERVATIVE,
    BALANCED,
    AGGRESSIVE;

    /**
     * The step as a variant ON TOP of [base] (the retention-budget-derived
     * params plus the run's count hint): every knob [base] carries that
     * this step does not name survives untouched.
     */
    fun applyTo(base: WindowedDiarizationParams): WindowedDiarizationParams = when (this) {
        BALANCED -> base
        CONSERVATIVE -> base.copy(
            stage2MaxDistance = CONSERVATIVE_STAGE2_MAX_DISTANCE,
            absorbFloorMinSec = CONSERVATIVE_ABSORB_FLOOR_MIN_SEC,
        )
        AGGRESSIVE -> base.copy(
            absorbFloorMinSec = AGGRESSIVE_ABSORB_FLOOR_MIN_SEC,
            absorbMaxDistance = AGGRESSIVE_ABSORB_MAX_DISTANCE,
        )
    }

    companion object {
        /**
         * The anti-collapse gate measured on the device (every within-voice
         * merge stayed at or under 0.172): only within-voice-tight merges
         * survive it, so fragment clusters of one voice stop becoming
         * speakers of their own.
         */
        const val CONSERVATIVE_STAGE2_MAX_DISTANCE = 0.19

        /**
         * A higher floor absorbs more sub-floor fragments into the dominant
         * voices: fewer, longer-lived speakers. UNMEASURED: no spike number
         * stands behind 15 s (the neighboring floor constants carry the
         * same caveat pending the real-audio bench); the direction is the
         * design's claim, the value is a conservative guess.
         */
        const val CONSERVATIVE_ABSORB_FLOOR_MIN_SEC = 15.0

        /**
         * A lower floor lets small real voices clear it and survive as
         * speakers. UNMEASURED: same caveat as the conservative floor
         * above.
         */
        const val AGGRESSIVE_ABSORB_FLOOR_MIN_SEC = 6.0

        /**
         * The tighter absorption gate (the shipped 0.45 accepted 2 wrong of
         * 24; tightening trades a little coverage for fewer wrong-s speaker
         * merges), so fewer small clusters land on the wrong big one.
         */
        const val AGGRESSIVE_ABSORB_MAX_DISTANCE = 0.40

        /**
         * The stored default (the preferences manager persists the enum
         * name); pinned equal to BALANCED.name by test so the literal
         * cannot drift.
         */
        const val DEFAULT_NAME = "BALANCED"

        /** An unknown stored value resolves to the default, never crashes a run. */
        fun fromName(name: String): SpeakerSensitivity =
            entries.firstOrNull { it.name == name } ?: BALANCED
    }
}
