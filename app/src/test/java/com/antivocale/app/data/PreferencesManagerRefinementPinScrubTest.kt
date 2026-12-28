package com.antivocale.app.data

import com.antivocale.app.testing.TempDataStoreRule
import com.antivocale.app.transcription.BuiltInBackendIds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1329: the refinement-pin scrub's own semantics on the REAL store.
 * The five arms that call it (the Models-tab delete arms, the
 * orchestrator's no-sibling heal arms, [ExternalModelDeleter]) are covered
 * elsewhere: the heal arms' mock test proves the arms ROUTE through the
 * member, the fake-backed tests prove the arms' observable outcomes. What
 * none of them can pin is what the delegation target actually does to the
 * store, so this class does: the compare-and-clear of
 * [PreferencesManagerImpl.clearRefinementPinIfNaming] clears a pin naming
 * the retired entry and spares every other value, and after a clear the
 * read lane already serves the cleared pin (the cache refresh rides inside
 * the edit's transform, the 1322 rule for this field). NOT byteman-gated;
 * runs in the plain battery. The RACE the single-transform form closes is
 * pinned structurally in
 * [PreferencesManagerRefinementPinWindowBytemanTest]: the old pair's read
 * and clear sat in one coroutine resumption with no suspension point
 * between them, so no deterministic behavioral interleave exists from test
 * code alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class PreferencesManagerRefinementPinScrubTest {

    private companion object {
        /** The retired entry the scrub is asked about. */
        const val RETIRED = BuiltInBackendIds.WHISPER
        /** Another backend the user may have pinned instead. */
        const val OTHER = BuiltInBackendIds.PARAKEET
    }

    @get:Rule
    val ds = TempDataStoreRule("pm-1329-scrub")

    private val prefs: PreferencesManagerImpl get() = ds.prefs

    @Test
    fun `the scrub clears a pin naming the retired entry and reports it`() = runTest {
        prefs.saveRefinementModelBackendId(RETIRED)
        assertEquals(RETIRED, prefs.refinementModelBackendId.first())

        val cleared = prefs.clearRefinementPinIfNaming(RETIRED)

        assertTrue("a matching pin must be cleared and reported", cleared)
        assertEquals("the read lane must serve the cleared pin once the scrub returns",
            "", prefs.refinementModelBackendId.first())
        val fresh = PreferencesManagerImpl(ds.context, ds.dataStore).apply { initialize() }
        assertEquals("the store itself must hold the cleared pin",
            "", fresh.refinementModelBackendId.first())
    }

    @Test
    fun `the scrub spares a pin that does not name the retired entry`() = runTest {
        // The common production case: no pin was ever written.
        var cleared = prefs.clearRefinementPinIfNaming(RETIRED)
        assertFalse("a never-written pin (default empty) is not the retired entry", cleared)
        assertEquals("", prefs.refinementModelBackendId.first())

        // The explicit other-entry pin: the user's choice stays.
        prefs.saveRefinementModelBackendId(OTHER)
        cleared = prefs.clearRefinementPinIfNaming(RETIRED)
        assertFalse("a pin naming another entry must not report a clear", cleared)
        assertEquals("a pin naming another entry must survive the scrub untouched",
            OTHER, prefs.refinementModelBackendId.first())
    }
}
