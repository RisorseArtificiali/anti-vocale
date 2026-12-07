package com.antivocale.app.ui.tabs

import com.antivocale.app.data.local.ProcessingContextConverter
import com.antivocale.app.transcription.ProcessingContext
import com.antivocale.app.ui.viewmodel.LogEntry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1060.6: the "Identify speakers" chip's row gating. Pure-function
 * pins like [ContextMenuActionsTest]: a delivered, unlabeled, non-subtitle
 * AUDIO row with a stored source offers the action; a labeled row offers
 * the VoicesChip instead (the same [speakerAnnotated] signal); a
 * pass-skip row (an honest skip token on an otherwise labeled-on run)
 * stays offered, because the windowed arm can succeed where the original
 * run's arm refused.
 */
class IdentifySpeakersActionTest {

    private fun entry(
        status: LogEntry.Status = LogEntry.Status.SUCCESS,
        type: LogEntry.Type = LogEntry.Type.AUDIO,
        filePath: String? = "/tmp/a.wav",
        processingContext: String? = null,
        speakerSkipReason: String? = null,
    ) = LogEntry(
        taskId = "t", type = type, status = status, result = "text",
        filePath = filePath, processingContext = processingContext,
        speakerSkipReason = speakerSkipReason
    )

    @Test
    fun `success audio row without labels offers the action`() {
        assertTrue(showsIdentifySpeakersAction(entry(), speakerAnnotated = null))
    }

    @Test
    fun `labeled row does not offer the action the voices chip owns it`() {
        assertFalse(showsIdentifySpeakersAction(entry(), speakerAnnotated = "Speaker 1: text"))
    }

    @Test
    fun `row without a stored path does not offer the action`() {
        assertFalse(showsIdentifySpeakersAction(entry(filePath = null), speakerAnnotated = null))
    }

    @Test
    fun `non-audio row does not offer the action`() {
        assertFalse(
            showsIdentifySpeakersAction(
                entry(type = LogEntry.Type.TEXT), speakerAnnotated = null))
    }

    @Test
    fun `error row does not offer the action retry is the re-run`() {
        assertFalse(
            showsIdentifySpeakersAction(
                entry(status = LogEntry.Status.ERROR), speakerAnnotated = null))
    }

    @Test
    fun `processing row does not offer the action`() {
        assertFalse(
            showsIdentifySpeakersAction(
                entry(status = LogEntry.Status.PROCESSING), speakerAnnotated = null))
    }

    @Test
    fun `subtitle-sourced row does not offer the action`() {
        val context = ProcessingContextConverter.toJson(
            ProcessingContext(decodePath = ProcessingContext.DECODE_PATH_SUBTITLE_IMPORT))
        assertFalse(
            showsIdentifySpeakersAction(entry(processingContext = context), speakerAnnotated = null))
    }

    @Test
    fun `pass-skip row still offers the action the windowed arm can succeed`() {
        // speakerSkipReason is not a gate: an unlabeled row whose run had
        // labels on but the pass refused (memory budget, no timeline) is
        // exactly the row this action retries.
        assertTrue(
            showsIdentifySpeakersAction(
                entry(speakerSkipReason = "no_timeline"), speakerAnnotated = null))
    }
}
