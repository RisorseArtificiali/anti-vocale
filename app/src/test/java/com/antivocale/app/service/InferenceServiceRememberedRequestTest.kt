package com.antivocale.app.service

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * TASK-1335 follow-up (av-fable 09:50): the ONE remember decision for a
 * same-id arrival at [InferenceService]’s requester map, extracted pure.
 * Two stories, both reachable on real callers:
 *
 *  1. PROTECTION: a same-id arrival the duplicate guard rejects (the id
 *     is still queued or mid-drain) must keep the LIVE entry, whose
 *     staged path is the file the run consumes and whose source and
 *     requester package are what the terminal reply routes by.
 *  2. REPLACEMENT: an id whose previous arrival was CANCELLED (a cancel
 *     removes the id from the in-flight set and closes the row but never
 *     forgets the entry, the only forgets riding the success and error
 *     reply paths) must REPLACE the stale entry when the caller reuses
 *     the id: the stale copy blinding exemption (c) to the new run's
 *     file, and misrouting the new run's reply, are the two defects the
 *     premortem follow-up names.
 */
@RunWith(RobolectricTestRunner::class)
class InferenceServiceRememberedRequestTest {

    private fun request(
        taskId: String = "X",
        filePath: String? = "/files/shared_audio/shared_1765773000000_0ddba11e.opus",
        source: String? = "tasker",
        requesterPackage: String? = "com.old.requester",
    ) = InferenceService.PendingRequest(
        taskId = taskId, requestType = "audio", prompt = "riassumi",
        filePath = filePath, source = source, requesterPackage = requesterPackage)

    /** STORY 1: the protection the putIfAbsent law exists for. */
    @Test
    fun `an in-flight id keeps the live entry`() {
        val live = request(filePath = "/files/shared_audio/live.opus")
        val twin = request(filePath = "/files/shared_audio/twin.opus")

        val remembered = InferenceService.rememberedRequest(live, twin, idInFlight = true)

        assertEquals("the rejected twin must not evict the live run's entry",
            live, remembered)
    }

    /** STORY 2: the hole the follow-up names. A cancelled id's stale entry
     *  (never forgotten) must not survive a NEW same-id request. */
    @Test
    fun `a reused id after a cancel replaces the stale entry`() {
        val stale = request(filePath = "/files/shared_audio/stale.opus",
            source = "tasker", requesterPackage = "com.old.requester")
        val fresh = request(filePath = "/files/shared_audio/fresh.opus",
            source = "share", requesterPackage = null)

        val remembered = InferenceService.rememberedRequest(stale, fresh, idInFlight = false)

        assertEquals("the cancelled arrival's entry must not blind the new run",
            fresh, remembered)
    }

    /** The fresh-id baseline: nothing remembered, the arrival wins. */
    @Test
    fun `a fresh id remembers the arrival`() {
        val first = request()

        val remembered = InferenceService.rememberedRequest(null, first, idInFlight = false)

        assertEquals(first, remembered)
    }
}
