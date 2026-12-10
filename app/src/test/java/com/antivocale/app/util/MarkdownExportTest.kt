package com.antivocale.app.util

import com.antivocale.app.util.MarkdownExport.Content
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * GH #211: the Markdown auto-save body. Pure contract: what the user chose,
 * what exists, and the fail-soft rules (never an empty or half-broken note).
 */
class MarkdownExportTest {

    private val transcript = "Allora: partiamo sabato mattina."
    private val summary = "Riassunto: partenza sabato."
    private val spec = { content: Content, summaryText: String? ->
        MarkdownExport.Spec(content, summaryText, "Trascrizione", "Riassunto")
    }

    @Test
    fun `null spec is the transcript only`() {
        assertEquals(transcript, MarkdownExport.body(null, transcript))
    }

    @Test
    fun `TRANSCRIPT ignores the summary`() {
        assertEquals(transcript, MarkdownExport.body(spec(Content.TRANSCRIPT, summary), transcript))
    }

    @Test
    fun `SUMMARY writes the summary section alone`() {
        assertEquals("## Riassunto\n\n$summary", MarkdownExport.body(spec(Content.SUMMARY, summary), transcript))
    }

    @Test
    fun `BOTH writes both sections transcript first`() {
        assertEquals(
            "## Trascrizione\n\n$transcript\n\n## Riassunto\n\n$summary",
            MarkdownExport.body(spec(Content.BOTH, summary), transcript),
        )
    }

    @Test
    fun `SUMMARY without a summary falls back to the transcript`() {
        assertEquals(transcript, MarkdownExport.body(spec(Content.SUMMARY, null), transcript))
        assertEquals(transcript, MarkdownExport.body(spec(Content.SUMMARY, "   "), transcript))
    }

    @Test
    fun `BOTH without a summary omits the section instead of writing an empty block`() {
        assertEquals(transcript, MarkdownExport.body(spec(Content.BOTH, null), transcript))
    }

    @Test
    fun `blank headings write the blocks bare still separated`() {
        val bare = MarkdownExport.Spec(Content.BOTH, summary, transcriptHeading = null, summaryHeading = "  ")
        assertEquals("$transcript\n\n$summary", MarkdownExport.body(bare, transcript))
    }

    @Test
    fun `BOTH with a blank transcript writes the summary alone (review 2026-12-11)`() {
        assertEquals("## Riassunto\n\n$summary",
            MarkdownExport.body(spec(Content.BOTH, summary), "   "))
    }

    @Test
    fun `fromStored falls back to TRANSCRIPT on unknown values`() {
        assertEquals(Content.TRANSCRIPT, Content.fromStored(null))
        assertEquals(Content.TRANSCRIPT, Content.fromStored("nonsense"))
        assertEquals(Content.BOTH, Content.fromStored("BOTH"))
    }
}
