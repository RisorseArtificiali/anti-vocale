package com.antivocale.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which completed requests post the result notification. Shares always did
 * (TASK-688); automatic voice notes (WhatsApp and WhatsApp Business) do too
 * (the zero-tap route otherwise leaves the result discoverable only by
 * opening History); Tasker/broadcast requests do too since TASK-1109
 * (pikatchu2k3 c2236bf0, scoped: notification only; auto-copy stays
 * share-only and the auto-save keeps its own TASK-820 gate). In-app
 * origins keep their silence.
 */
class ResultNotificationPolicyTest {

    @Test
    fun `shares, automatic voice notes and Tasker broadcasts post the result notification`() {
        assertTrue(InferenceService.postsResultNotification(isShareRequest = true, InferenceService.SOURCE_SHARE))
        assertTrue(InferenceService.postsResultNotification(isShareRequest = false, InferenceService.SOURCE_VOICE_NOTE))
        // TASK-1109: a null source IS the Tasker/broadcast origin (the one
        // shape with a reply listener; every other origin names its source).
        assertTrue(InferenceService.postsResultNotification(isShareRequest = false, null))
    }

    @Test
    fun `in-app origins stay without a result notification`() {
        listOf(
            InferenceService.SOURCE_BROWSE,
            InferenceService.SOURCE_FOLDER_WATCH,
            InferenceService.SOURCE_RETRANSCRIBE,
            InferenceService.SOURCE_BENCHMARK,
        ).forEach { source ->
            assertFalse("source=$source", InferenceService.postsResultNotification(isShareRequest = false, source))
        }
    }

    /**
     * TASK-889: a cold-start sweep note is one of a burst; the per-note
     * SUCCESS post would stack N notifications on a 3-slot shade, so the
     * sweep's digest replaces them. The History row and auto-save are not
     * gated by this policy; only the notification is.
     */
    @Test
    fun `a catch-up sweep note suppresses the per-note result notification`() {
        assertFalse(InferenceService.postsResultNotification(
            isShareRequest = false, InferenceService.SOURCE_VOICE_NOTE, catchup = true))
        // The flag off (every live detection) keeps the zero-tap promise.
        assertTrue(InferenceService.postsResultNotification(
            isShareRequest = false, InferenceService.SOURCE_VOICE_NOTE, catchup = false))
    }
}
