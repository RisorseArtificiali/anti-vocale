package com.antivocale.app.util

import android.content.Context
import com.antivocale.app.R
import com.antivocale.app.data.PreferencesManager
import kotlinx.coroutines.flow.first

/**
 * GH #211: assembles the Markdown auto-save body from the transcript and the
 * AI summary. Pure Kotlin, no Android types: the choice, the parts and the
 * (localized) section headings arrive in a [Spec] built by the caller, so
 * this stays JVM-testable and the file shape is decided in one place.
 *
 * The body carries sections, no title: the file name is the note's title in
 * every Markdown-based tool (Obsidian derives it), so a heading would
 * duplicate it.
 *
 * Fail-soft by construction: a missing summary never produces an empty or
 * half-broken note. A request for SUMMARY without one falls back to the
 * transcript (the content that exists), and BOTH omits the missing section
 * rather than writing an empty block.
 */
object MarkdownExport {

    /**
     * GH #211: the spec for a completion save, from the preferences: null
     * when the export format is not MD (the caller then passes no spec and
     * saveAuto ignores it), and the complete spec otherwise, summary
     * included. [readSummary] runs ONLY when a summary can reach the file
     * (format MD, content not TRANSCRIPT): TXT saves and TRANSCRIPT-only
     * saves cost no database read. The format preference is read a second
     * time inside saveAuto: a format change racing the save degrades to a
     * transcript-only file at worst, never a wrong-format write.
     */
    suspend fun specFor(
        context: Context,
        preferencesManager: PreferencesManager,
        readSummary: suspend () -> String?,
    ): Spec? {
        val format = SubtitleFormatter.Format.fromStored(
            preferencesManager.transcriptExportFormat.first())
        if (format != SubtitleFormatter.Format.MD) return null
        val content = Content.fromStored(preferencesManager.markdownExportContent.first())
        return Spec(
            content = content,
            summary = if (content == Content.TRANSCRIPT) null else readSummary(),
            transcriptHeading = context.getString(R.string.markdown_heading_transcript),
            summaryHeading = context.getString(R.string.markdown_heading_summary),
        )
    }

    /** What the .md file carries; stored as its name in DataStore. */
    enum class Content {
        TRANSCRIPT, SUMMARY, BOTH;

        companion object {
            /** Unknown stored values fall back to TRANSCRIPT (the old .txt behavior). */
            fun fromStored(value: String?): Content =
                entries.firstOrNull { it.name == value } ?: TRANSCRIPT
        }
    }

    /**
     * @param content the user's what-to-export choice
     * @param summary the AI summary as stored on the log row; null when the
     * pass did not run or produced none
     * @param transcriptHeading localized "Transcript" section heading; null
     * writes the block bare (still separated by a blank line)
     * @param summaryHeading localized "Summary" section heading, same rule
     */
    data class Spec(
        val content: Content,
        val summary: String?,
        val transcriptHeading: String?,
        val summaryHeading: String?,
    )

    /**
     * The .md body for [transcript] under [spec]. A null spec is the
     * transcript-only Markdown file (the total fallback for callers that
     * have no summary plumbing).
     */
    fun body(spec: Spec?, transcript: String): String {
        if (spec == null) return transcript.trim()
        val summary = spec.summary?.trim().orEmpty()
        val wantSummary = spec.content != Content.TRANSCRIPT && summary.isNotEmpty()
        // SUMMARY with no summary falls back to the transcript, as does
        // plain TRANSCRIPT: the file always carries what exists.
        if (!wantSummary) return transcript.trim()
        val summarySection = section(spec.summaryHeading, summary)
        if (spec.content == Content.SUMMARY) return summarySection
        // The transcript section follows the same emptiness rule as the
        // summary's: BOTH with no transcript text writes the summary alone.
        val transcriptSection = section(spec.transcriptHeading, transcript)
        if (transcriptSection.isEmpty()) return summarySection
        return transcriptSection + "\n\n" + summarySection
    }

    private fun section(heading: String?, text: String): String {
        val body = text.trim()
        // A section exists only when its text does: a blank body yields no
        // block at all, never a dangling heading (the summary and the
        // transcript follow the same rule).
        if (body.isEmpty()) return ""
        return if (heading.isNullOrBlank()) body else "## $heading\n\n$body"
    }
}
