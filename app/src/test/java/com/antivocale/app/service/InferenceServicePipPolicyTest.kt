package com.antivocale.app.service

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Maintainer decision 2026-12-18 (trial round 3): only a run the LOCAL
 * user started from a foreground gesture may take the screen via PiP when
 * they leave the app mid-run. Automation origins (WhatsApp voice notes,
 * folder watch, the Tasker broadcast shape, the Open Transcribe provider
 * serving another app's user) transcribe silently: with voice-note
 * detection armed a run is in flight almost continuously, and the old
 * global isTranscribing flag popped the Transcribing window on nearly
 * every app switch.
 */
class InferenceServicePipPolicyTest {

    @Test
    fun `user-gesture sources may pip`() {
        assertEquals(
            listOf(true, true, true, true),
            listOf(
                InferenceService.SOURCE_SHARE,
                InferenceService.SOURCE_BROWSE,
                InferenceService.SOURCE_RETRANSCRIBE,
                InferenceService.SOURCE_BENCHMARK,
            ).map { InferenceService.mayPip(it) }
        )
    }

    @Test
    fun `automation sources never pip`() {
        assertEquals(
            listOf(false, false, false),
            listOf(
                null, // the Tasker/broadcast origin (the reply-listener shape)
                InferenceService.SOURCE_VOICE_NOTE, // WhatsApp detection and catch-up
                InferenceService.SOURCE_FOLDER_WATCH, // the scheduled worker
            ).map { InferenceService.mayPip(it) }
        )
    }

    @Test
    fun `the opentranscribe provider never pips`() {
        // Another app's user asked for the transcription; their reading
        // happens in their app, so our floating window would hijack it.
        assertEquals(
            false,
            InferenceService.mayPip(
                com.antivocale.app.service.OpenTranscribeProviderService.SOURCE_OPENTRANSCRIBE)
        )
    }
}
