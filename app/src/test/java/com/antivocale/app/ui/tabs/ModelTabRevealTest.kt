package com.antivocale.app.ui.tabs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1308: pins the ModelTab reveal decision core. The emulator repro:
 * the device-fit filter hides the llm entry, nav dest=models:llm acks ok
 * and arms a reveal that cannot scroll; the filter comes off and a SECOND
 * nav dest=models:llm must re-launch the effect and scroll, where the old
 * value-keyed flag made the same-value write a no-op that silenced it.
 */
class ModelTabRevealTest {

    @Test
    fun `second request for the same target refires the pending reveal`() {
        val first = PendingReveal(seq = 11, target = "llm")
        val second = PendingReveal(seq = 12, target = "llm")
        assertTrue(rearmsReveal(first, second))
    }

    @Test
    fun `arming from idle and changing target refire, a replayed request does not`() {
        val first = PendingReveal(seq = 11, target = "llm")
        assertTrue(rearmsReveal(null, first))
        assertTrue(rearmsReveal(first, first.copy(target = "gemma")))
        assertFalse(rearmsReveal(first, first.copy()))
    }

    @Test
    fun `reveal consumes only on attached coordinates`() {
        // Never composed in this session: nothing held.
        assertEquals(RevealAction.StayPending, revealAction<String>(null) { true })
        // Composed once, then filtered out: stale detached coordinates.
        assertEquals(RevealAction.StayPending, revealAction("coords") { false })
        val scroll = revealAction("coords") { true }
        assertTrue(scroll is RevealAction.ScrollAndConsume)
        assertEquals("coords", (scroll as RevealAction.ScrollAndConsume<*>).coords)
    }

    @Test
    fun `coordinator repro sequence scrolls on the second request`() {
        // Request 1 while the filter hides the entry: no coordinates held,
        // so the effect stays pending and the request stays armed.
        var armed: PendingReveal? = null
        val first = PendingReveal(seq = 1, target = "llm")
        if (rearmsReveal(armed, first)) armed = first
        assertEquals(RevealAction.StayPending, revealAction<String>(null) { true })
        // Filter off (coordinates attach), request 2 for the SAME target:
        // the effect must launch again and this time scroll and consume.
        val second = PendingReveal(seq = 2, target = "llm")
        val scrolled = rearmsReveal(armed, second) &&
            revealAction("coords") { true } is RevealAction.ScrollAndConsume
        assertTrue("the second request must re-launch the reveal", scrolled)
    }
}
