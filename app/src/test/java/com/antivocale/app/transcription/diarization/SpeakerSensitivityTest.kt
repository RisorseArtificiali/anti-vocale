package com.antivocale.app.transcription.diarization

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1095: the sensitivity-step mapping pin. The constraints (the
 * 2026-12-03 design, from the 2026-11-30 device calibration): BALANCED
 * reproduces the shipped params EXACTLY (today's behavior must not move),
 * each other step differs from its base only in its two named knobs, and
 * no step may push stage2MaxDistance above the shipped value of 0.22
 * (0.25, the pre-recalibration incident value, fused both voices of the 2-voice interview on the RMX3853; the bound is
 * absolute) or touch the clustering threshold at all.
 */
class SpeakerSensitivityTest {

    private val shipped = WindowedDiarizationParams()

    @Test
    fun `balanced reproduces the shipped defaults exactly`() {
        assertEquals(shipped, SpeakerSensitivity.BALANCED.applyTo(shipped))
        // The real construction-site shape: the step layers on top of the
        // budget-derived params, so a BALANCED run must carry them as-is.
        val budgeted = WindowedDiarizationParams.forRetentionBudget(
            512L * 1024 * 1024, 16000).copy(speakerCountHint = 3)
        assertEquals(budgeted, SpeakerSensitivity.BALANCED.applyTo(budgeted))
    }

    @Test
    fun `conservative differs from its base only in the two named knobs`() {
        val base = WindowedDiarizationParams(windowSec = 420.0, maxPieces = 1234)
        val tuned = SpeakerSensitivity.CONSERVATIVE.applyTo(base)
        assertEquals(
            base.copy(
                stage2MaxDistance = SpeakerSensitivity.CONSERVATIVE_STAGE2_MAX_DISTANCE,
                absorbFloorMinSec = SpeakerSensitivity.CONSERVATIVE_ABSORB_FLOOR_MIN_SEC),
            tuned)
    }

    @Test
    fun `aggressive differs from its base only in the two named knobs`() {
        val base = WindowedDiarizationParams(windowSec = 420.0, maxPieces = 1234)
        val tuned = SpeakerSensitivity.AGGRESSIVE.applyTo(base)
        assertEquals(
            base.copy(
                absorbFloorMinSec = SpeakerSensitivity.AGGRESSIVE_ABSORB_FLOOR_MIN_SEC,
                absorbMaxDistance = SpeakerSensitivity.AGGRESSIVE_ABSORB_MAX_DISTANCE),
            tuned)
    }

    @Test
    fun `no step pushes stage2 past the shipped value, the fusion-collapse bound`() {
        SpeakerSensitivity.entries.forEach { step ->
            assertTrue(
                "$step must keep stage2MaxDistance at or under the shipped " +
                    "${shipped.stage2MaxDistance}, got ${step.applyTo(shipped).stage2MaxDistance}",
                step.applyTo(shipped).stage2MaxDistance <= shipped.stage2MaxDistance)
        }
    }

    @Test
    fun `no step touches the clustering threshold`() {
        SpeakerSensitivity.entries.forEach { step ->
            assertEquals(
                "the clustering threshold is the knob the mapping must never move",
                shipped.threshold, step.applyTo(shipped).threshold)
        }
    }

    @Test
    fun `an unknown stored name resolves to the default step`() {
        assertEquals(SpeakerSensitivity.BALANCED, SpeakerSensitivity.fromName("bogus"))
        assertEquals(SpeakerSensitivity.BALANCED, SpeakerSensitivity.fromName(""))
        SpeakerSensitivity.entries.forEach { step ->
            assertEquals(step, SpeakerSensitivity.fromName(step.name))
        }
    }

    @Test
    fun `the stored default literal names the balanced step`() {
        assertEquals(SpeakerSensitivity.BALANCED.name, SpeakerSensitivity.DEFAULT_NAME)
    }
}
