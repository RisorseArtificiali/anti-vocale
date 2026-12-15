package com.antivocale.app.util

import com.antivocale.app.transcription.TimedSegment
import com.antivocale.app.util.SubtitleFormatter.Format
import com.antivocale.app.util.SubtitleFormatter.resolveExport
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * GH #223 / TASK-1195, the suffix-follows-resolution rule: the file name
 * is derived from the format resolveExport RETURNS, never the format the
 * user asked for. A TXT_TIMED degraded to plain text (no cues, or a
 * failed-chunk row) must not be named _timed; an SRT_WORD with honest cues
 * must be.
 */
class ExportFileNamerDegradationTest {

    private val audio = "/a/John-Best-Joke.mp4"

    private val cues = listOf(
        TimedSegment(startMs = 0, endMs = 1_000, text = "ciao"),
        TimedSegment(startMs = 1_000, endMs = 2_000, text = "a tutti"),
    )

    private fun stemName(format: Format): String =
        ExportFileNamer.fileName(audio, ExportFileNamer.Scheme.AUDIO_STEM, format)!!

    @Test
    fun `timed txt with cues keeps the _timed suffix`() {
        val d = resolveExport(Format.TXT_TIMED, "ciao a tutti", cues, 0)
        assertEquals(Format.TXT_TIMED, d.format)
        assertEquals("John-Best-Joke_timed.txt", stemName(d.format))
    }

    @Test
    fun `timed txt without cues degrades to plain txt and drops the suffix`() {
        val d = resolveExport(Format.TXT_TIMED, "ciao a tutti", emptyList(), 0)
        assertEquals(Format.TXT, d.format)
        assertEquals("John-Best-Joke.txt", stemName(d.format))
    }

    @Test
    fun `timed txt on a failed-chunk row degrades and drops the suffix`() {
        val d = resolveExport(Format.TXT_TIMED, "ciao a tutti", cues, 2)
        assertEquals(Format.TXT, d.format)
        assertEquals("John-Best-Joke.txt", stemName(d.format))
    }

    @Test
    fun `plain txt never carries a suffix, cues or not`() {
        assertEquals(Format.TXT, resolveExport(Format.TXT, "ciao", cues, 0).format)
        assertEquals("John-Best-Joke.txt", stemName(Format.TXT))
    }

    @Test
    fun `srt with cues stays srt and stays unsuffixed`() {
        val d = resolveExport(Format.SRT, "ciao a tutti", cues, 0)
        assertEquals(Format.SRT, d.format)
        assertEquals("John-Best-Joke.srt", stemName(d.format))
    }

    @Test
    fun `srt without cues degrades to plain txt`() {
        val d = resolveExport(Format.SRT, "ciao a tutti", emptyList(), 0)
        assertEquals(Format.TXT, d.format)
        assertEquals("John-Best-Joke.txt", stemName(d.format))
    }

    @Test
    fun `srt word with cues carries the _word suffix`() {
        val d = resolveExport(Format.SRT_WORD, "ciao a tutti", cues, 0)
        assertEquals(Format.SRT_WORD, d.format)
        assertEquals("John-Best-Joke_word.srt", stemName(d.format))
    }

    @Test
    fun `srt word on a failed-chunk row degrades and drops the suffix`() {
        val d = resolveExport(Format.SRT_WORD, "ciao a tutti", cues, 1)
        assertEquals(Format.TXT, d.format)
        assertEquals("John-Best-Joke.txt", stemName(d.format))
    }

    @Test
    fun `vtt with cues keeps its own extension and no suffix`() {
        val d = resolveExport(Format.VTT, "ciao a tutti", cues, 0)
        assertEquals(Format.VTT, d.format)
        assertEquals("John-Best-Joke.vtt", stemName(d.format))
    }

    @Test
    fun `vtt without cues degrades to plain txt`() {
        val d = resolveExport(Format.VTT, "ciao a tutti", emptyList(), 0)
        assertEquals(Format.TXT, d.format)
        assertEquals("John-Best-Joke.txt", stemName(d.format))
    }
}
