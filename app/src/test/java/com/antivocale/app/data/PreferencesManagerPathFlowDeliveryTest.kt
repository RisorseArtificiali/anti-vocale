package com.antivocale.app.data

import android.app.Application
import com.antivocale.app.testing.TempDataStoreRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1271: the delivery contract the ModelViewModel saved-path collector
 * relies on. The per-entry sherpaModelPath flow's FIRST emission is the
 * cache-served onStart warm-up, so a path write that landed BEFORE a
 * subscriber exists is still delivered to that later subscriber: this is
 * the property a consumer must collect WITHOUT a drop(1) (the pre-fix
 * collector discarded exactly this emission, and the flow's
 * distinctUntilChanged then suppressed the identical DataStore re-emission,
 * so a write racing the consumer's construction-to-subscription window was
 * swallowed and presence re-derivation never fired; the CI forensics sit in
 * the TASK-1271 notes). The consumer's own subscription policy cannot be
 * pinned deterministically here because the ViewModel launches its
 * collector on hard-coded Dispatchers.IO; this suite pins the flow side of
 * the contract on the real implementation (same harness argument as
 * [PreferencesManagerGuardedFlowTest]: the store runs on real IO threads).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PreferencesManagerPathFlowDeliveryTest {

    @get:Rule
    val store = TempDataStoreRule("path-flow-delivery")

    @Test
    fun `a write landed before subscription is the first emission for a later subscriber`() = runBlocking {
        val prefs = store.prefs
        // The write completes (DataStore commit + in-memory cache update)
        // BEFORE any subscriber exists: the slow-host shape where the
        // consumer's collector subscription loses the race to the write.
        prefs.saveSherpaModelPath("gigaam", "/early-write")

        val received = withTimeoutOrNull(5_000) { prefs.sherpaModelPath("gigaam").first() }

        assertEquals(
            "the cache-served warm-up must carry a pre-subscription write",
            "/early-write", received)
    }

    @Test
    fun `a cleared preference before subscription is delivered as null, not skipped`() = runBlocking {
        val prefs = store.prefs
        prefs.saveSherpaModelPath("whisper", "/later-overwritten")
        prefs.clearSherpaModelPath("whisper")

        // Arrival is asserted separately from the value: a plain null result
        // cannot distinguish "null delivered" from "no emission ever"
        // (withTimeoutOrNull times out to null too).
        var arrived = false
        val received = withTimeoutOrNull(5_000) {
            prefs.sherpaModelPath("whisper")
                .onEach { arrived = true }
                .first()
        }

        assertTrue("a fresh null must ARRIVE as an emission: a consumer keying on map membership must see the clear", arrived)
        assertEquals(null, received)
    }
}
