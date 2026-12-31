package com.antivocale.app.data

import com.antivocale.app.data.local.LogEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1125 slice 3: the adapter's whole contract is pass-through, so the
 * pins are exactly that. The text is NOT read from any column of the row:
 * the one derivation lives in LogsViewModel.fullTextOf (suspend,
 * store-backed), the adapter takes its result as a parameter, and a wrong
 * hand-off here would desynchronize entity intervals from the rendered row.
 */
class HistoryRowEntityExtractionAdapterTest {

    private fun row(
        timestamp: Long = 1_767_000_000_000,
        originTimestampMs: Long? = null,
        originDayOnly: Boolean = false,
        languagePin: String? = null,
        detectedLanguage: String? = null,
        result: String = "stored result column",
    ) = LogEntity(
        id = "row-1",
        timestamp = timestamp,
        taskId = "task-1",
        type = "audio",
        status = "SUCCESS",
        result = result,
        originTimestampMs = originTimestampMs,
        originDayOnly = originDayOnly,
        languagePin = languagePin,
        detectedLanguage = detectedLanguage,
    )

    @Test
    fun `a fully populated row passes every field through unchanged`() {
        val extraction = HistoryRowEntityExtractionAdapter.fromRow(
            row(
                timestamp = 1_700_000_123_456,
                originTimestampMs = 1_699_999_000_000,
                originDayOnly = true,
                languagePin = "it",
                detectedLanguage = "de",
            ),
            rowText = "Speaker 1: ci vediamo domani",
        )
        assertEquals("Speaker 1: ci vediamo domani", extraction.text)
        assertEquals(1_700_000_123_456, extraction.timestampMs)
        assertEquals(1_699_999_000_000, extraction.originTimestampMs)
        assertTrue(extraction.originDayOnly)
        assertEquals("it", extraction.languagePin)
        assertEquals("de", extraction.detectedLanguage)
    }

    @Test
    fun `a legacy row's null language and absent origin stay null and false`() {
        val extraction = HistoryRowEntityExtractionAdapter.fromRow(
            row(languagePin = null, detectedLanguage = null),
            rowText = "plain stored text",
        )
        assertNull(extraction.originTimestampMs)
        assertFalse(extraction.originDayOnly)
        assertNull(extraction.languagePin)
        assertNull(extraction.detectedLanguage)
    }

    @Test
    fun `the text parameter wins verbatim over the row's own stored columns`() {
        // The anti-second-derivation pin: the adapter must not fall back to
        // the result column (or trim, or re-derive) when the two disagree;
        // the parameter is the string the row shows, full stop.
        val extraction = HistoryRowEntityExtractionAdapter.fromRow(
            row(result = "the inline prefix the list field holds"),
            rowText = "the reassembled full text the row shows",
        )
        assertEquals("the reassembled full text the row shows", extraction.text)
    }
}
