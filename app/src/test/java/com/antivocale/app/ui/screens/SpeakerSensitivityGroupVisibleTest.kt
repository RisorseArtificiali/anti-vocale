package com.antivocale.app.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1095: the relevance gate pin. The diarization knob group renders
 * only while the speaker pass can run (labels enabled); the pass never
 * runs otherwise, so a non-relevant context must never render any knob of
 * the group (the TASK-631 visibility principle, applied here).
 */
class SpeakerSensitivityGroupVisibleTest {

    @Test
    fun `the group is invisible while speaker labels are off`() {
        assertFalse(speakerSensitivityGroupVisible(speakerLabelsEnabled = false))
    }

    @Test
    fun `the group is visible while speaker labels are on`() {
        assertTrue(speakerSensitivityGroupVisible(speakerLabelsEnabled = true))
    }
}
