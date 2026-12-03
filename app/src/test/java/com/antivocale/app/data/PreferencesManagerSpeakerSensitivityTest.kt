package com.antivocale.app.data

import com.antivocale.app.transcription.diarization.SpeakerSensitivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import com.antivocale.app.testing.TempDataStoreRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.app.Application

/**
 * TASK-1095: the sensitivity preference's round trip through the REAL
 * PreferencesManagerImpl (the TempDataStoreRule production wiring): an
 * unset store reads the BALANCED default, a saved step name reads back
 * verbatim, and the consumer's parse (SpeakerSensitivity.fromName) maps
 * the stored value onto the step the orchestrator will apply.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PreferencesManagerSpeakerSensitivityTest {

    @get:Rule
    val ds = TempDataStoreRule("prefs-speaker-sensitivity")

    @Test
    fun `an unset store reads the balanced default`() = runTest {
        assertEquals(
            PreferencesManager.DEFAULT_SPEAKER_SENSITIVITY,
            ds.prefs.speakerSensitivity.first())
        assertEquals(
            SpeakerSensitivity.BALANCED,
            SpeakerSensitivity.fromName(ds.prefs.speakerSensitivity.first()))
    }

    @Test
    fun `a saved step round-trips verbatim and parses back to the step`() = runTest {
        SpeakerSensitivity.entries.forEach { step ->
            ds.prefs.saveSpeakerSensitivity(step.name)
            assertEquals(step.name, ds.prefs.speakerSensitivity.first())
            assertEquals(step, SpeakerSensitivity.fromName(ds.prefs.speakerSensitivity.first()))
        }
    }

    @Test
    fun `a hand-edited unknown value reads back verbatim and resolves to balanced`() = runTest {
        ds.prefs.saveSpeakerSensitivity("AGGRESSIVE")
        ds.prefs.saveSpeakerSensitivity("not-a-step")
        assertEquals("not-a-step", ds.prefs.speakerSensitivity.first())
        assertEquals(SpeakerSensitivity.BALANCED, SpeakerSensitivity.fromName("not-a-step"))
    }
}
