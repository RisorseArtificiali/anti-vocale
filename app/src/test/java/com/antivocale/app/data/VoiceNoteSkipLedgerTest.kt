package com.antivocale.app.data

import com.antivocale.app.testing.TempDataStoreRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * TASK-1187: the skip ledger's own contract (persistence, bound, and the
 * unreadable-storage recovery), on the REAL PreferencesManagerImpl over a
 * temp DataStore. The enqueue-level terminality (a redelivered skip never
 * resolves again) lives in VoiceNoteIncomingOnlyEnqueueTest.
 */
@RunWith(RobolectricTestRunner::class)
class VoiceNoteSkipLedgerTest {

    @get:Rule
    val dataStore = TempDataStoreRule("skip-ledger")

    @Test
    fun `record makes a task id terminally skipped`() = runBlocking {
        val ledger = VoiceNoteSkipLedger(dataStore.prefs)
        assertFalse(ledger.hasSkipped("voicenote_PTT-1.opus"))
        ledger.record("voicenote_PTT-1.opus", VoiceNoteSource.WHATSAPP)
        assertTrue(ledger.hasSkipped("voicenote_PTT-1.opus"))
        assertFalse(ledger.hasSkipped("voicenote_PTT-2.opus"))
        assertEquals("the record owns the skip counter too",
            1, dataStore.prefs.voiceNoteIncomingSkipCount.first())
        assertEquals("and only its own client's",
            0, dataStore.prefs.voiceNoteBusinessIncomingSkipCount.first())
    }

    @Test
    fun `the ledger survives its owner (a process-death redelivery stays terminal)`() = runBlocking {
        // A SECOND ledger instance over the same store is the process-death
        // simulation: the RAM mirror must reload from DataStore.
        VoiceNoteSkipLedger(dataStore.prefs).record("voicenote_PTT-1.opus", VoiceNoteSource.WHATSAPP)
        assertTrue(VoiceNoteSkipLedger(dataStore.prefs).hasSkipped("voicenote_PTT-1.opus"))
    }

    @Test
    fun `the cap trims the oldest ids, newest stay terminal`() = runBlocking {
        val ledger = VoiceNoteSkipLedger(dataStore.prefs)
        repeat(VoiceNoteSkipLedger_CAP + 5) { ledger.record("voicenote_PTT-$it.opus", VoiceNoteSource.WHATSAPP) }
        assertFalse("the oldest id aged out", ledger.hasSkipped("voicenote_PTT-0.opus"))
        assertTrue("the newest id is terminal", ledger.hasSkipped("voicenote_PTT-${VoiceNoteSkipLedger_CAP + 4}.opus"))
    }

    @Test
    fun `unreadable storage starts empty instead of failing`() = runBlocking {
        dataStore.prefs.saveVoiceNoteSkippedLedgerJson("not a json array{{{")
        val ledger = VoiceNoteSkipLedger(dataStore.prefs)
        assertFalse(ledger.hasSkipped("voicenote_PTT-1.opus"))
        // The recovery keeps recording working after the wipe.
        ledger.record("voicenote_PTT-1.opus", VoiceNoteSource.WHATSAPP)
        assertTrue(ledger.hasSkipped("voicenote_PTT-1.opus"))
    }

    private companion object {
        // The ledger's CAP is private; the test pins the constant's VALUE
        // so an accidental change here is a deliberate review decision.
        const val VoiceNoteSkipLedger_CAP = 500
    }
}
