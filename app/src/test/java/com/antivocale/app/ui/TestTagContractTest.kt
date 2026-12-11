package com.antivocale.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * TASK-1159: pins the uiautomator tag literals. The consumers are external
 * device scripts (uiautomator resource ids), so a rename breaks them with no
 * compile-time signal; this test is the CI tripwire, the repo's convention
 * for contract literals (AppNavigationTest, BackendRegistryTest). The
 * formats, not the values: the id suffix rides each row/card.
 */
class TestTagContractTest {

    @Test
    fun `history tab tag formats are stable`() {
        assertEquals("history_row_%s", TestTags.HISTORY_ROW)
        assertEquals("history_transcript_%s", TestTags.HISTORY_TRANSCRIPT)
        assertEquals("history_summary_%s", TestTags.HISTORY_SUMMARY)
        assertEquals("history_playback_%s", TestTags.HISTORY_PLAYBACK)
        assertEquals("history_skip_%s", TestTags.HISTORY_SKIP)
        assertEquals("history_speed_%s", TestTags.HISTORY_SPEED)
        assertEquals("history_search_field", TestTags.HISTORY_SEARCH_FIELD)
        assertEquals("history_empty_state", TestTags.HISTORY_EMPTY_STATE)
    }

    @Test
    fun `models tab tag formats are stable`() {
        assertEquals("model_card_%s_%s", TestTags.MODEL_CARD)
        assertEquals("model_recovery_banner", TestTags.MODEL_RECOVERY_BANNER)
    }
}
