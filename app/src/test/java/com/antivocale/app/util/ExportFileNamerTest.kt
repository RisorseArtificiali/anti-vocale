package com.antivocale.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.antivocale.app.util.SubtitleFormatter.Format
import java.time.LocalDate

/**
 * GH #185: the audio-derived export file names. The requester's exact
 * shapes ("Hello.ogg" -> "Hello.ogg.txt", "Hello_<DATE>.ogg.txt") are
 * pinned here so the extension placement cannot drift.
 */
class ExportFileNamerTest {

    private val today = LocalDate.of(2026, 11, 6)

    @Test
    fun `audio name keeps its extension and gains txt`() {
        assertEquals(
            "Hello.ogg.txt",
            ExportFileNamer.txtFileName("/storage/Hello.ogg", ExportFileNamer.Scheme.AUDIO_NAME, today))
    }

    @Test
    fun `dated scheme inserts the ISO date inside the audio extension`() {
        assertEquals(
            "Hello_2026-11-06.ogg.txt",
            ExportFileNamer.txtFileName("/storage/Hello.ogg", ExportFileNamer.Scheme.AUDIO_NAME_DATE, today))
    }

    @Test
    fun `only the file name is used, never the directories`() {
        assertEquals(
            "meeting.m4a.txt",
            ExportFileNamer.txtFileName(
                "/data/user/0/com.antivocale.app/files/shared_audio/meeting.m4a",
                ExportFileNamer.Scheme.AUDIO_NAME, today))
    }

    @Test
    fun `extensionless audio names append the date before txt`() {
        assertEquals(
            "recording_2026-11-06.txt",
            ExportFileNamer.txtFileName("/tmp/recording", ExportFileNamer.Scheme.AUDIO_NAME_DATE, today))
        assertEquals(
            "recording.txt",
            ExportFileNamer.txtFileName("/tmp/recording", ExportFileNamer.Scheme.AUDIO_NAME, today))
    }

    @Test
    fun `a leading-dot name has no real extension so it is not split`() {
        assertEquals(
            ".ogg_2026-11-06.txt",
            ExportFileNamer.txtFileName("/tmp/.ogg", ExportFileNamer.Scheme.AUDIO_NAME_DATE, today))
    }

    @Test
    fun `unknown audio yields null so callers keep their current naming`() {
        assertNull(ExportFileNamer.txtFileName(null, ExportFileNamer.Scheme.AUDIO_NAME, today))
        assertNull(ExportFileNamer.txtFileName("", ExportFileNamer.Scheme.AUDIO_NAME_DATE, today))
        assertNull(ExportFileNamer.txtFileName("   ", ExportFileNamer.Scheme.AUDIO_NAME, today))
        assertNull(ExportFileNamer.txtFileName("/storage/.", ExportFileNamer.Scheme.AUDIO_NAME, today))
        assertNull(ExportFileNamer.txtFileName("/storage/..", ExportFileNamer.Scheme.AUDIO_NAME_DATE, today))
    }

    @Test
    fun `a directory-shaped path reduces to its last segment`() {
        assertEquals(
            "note.wav.txt",
            ExportFileNamer.txtFileName("WhatsApp/Media/note.wav", ExportFileNamer.Scheme.AUDIO_NAME, today))
    }

    @Test
    fun `multi-dot names split on the last extension only`() {
        assertEquals(
            "clip.part2_2026-11-06.opus.txt",
            ExportFileNamer.txtFileName("/a/clip.part2.opus", ExportFileNamer.Scheme.AUDIO_NAME_DATE, today))
    }

    // ---- GH #185 golden pins (written BEFORE the AUDIO_STEM refactor; the
    // two shapes above and these must stay byte-identical through it). ----

    @Test
    fun `golden AUDIO_NAME shape is name plus txt`() {
        assertEquals(
            "Hello.ogg.txt",
            ExportFileNamer.fileName("/storage/Hello.ogg", ExportFileNamer.Scheme.AUDIO_NAME,
                Format.TXT, today))
    }

    @Test
    fun `golden AUDIO_NAME_DATE shape is date inside the audio extension`() {
        assertEquals(
            "Hello_2026-11-06.ogg.txt",
            ExportFileNamer.fileName("/storage/Hello.ogg", ExportFileNamer.Scheme.AUDIO_NAME_DATE,
                Format.TXT, today))
    }

    // ---- GH #223 / TASK-1195: the AUDIO_STEM scheme. ----

    /** The reporter's exact table: John-Best-Joke.mp4 across all six formats. */
    @Test
    fun `stem arm names the file after the audio stem for every format`() {
        assertEquals("John-Best-Joke.txt",
            ExportFileNamer.fileName("/a/John-Best-Joke.mp4", ExportFileNamer.Scheme.AUDIO_STEM, Format.TXT, today))
        assertEquals("John-Best-Joke_timed.txt",
            ExportFileNamer.fileName("/a/John-Best-Joke.mp4", ExportFileNamer.Scheme.AUDIO_STEM, Format.TXT_TIMED, today))
        assertEquals("John-Best-Joke.srt",
            ExportFileNamer.fileName("/a/John-Best-Joke.mp4", ExportFileNamer.Scheme.AUDIO_STEM, Format.SRT, today))
        assertEquals("John-Best-Joke_word.srt",
            ExportFileNamer.fileName("/a/John-Best-Joke.mp4", ExportFileNamer.Scheme.AUDIO_STEM, Format.SRT_WORD, today))
        assertEquals("John-Best-Joke.vtt",
            ExportFileNamer.fileName("/a/John-Best-Joke.mp4", ExportFileNamer.Scheme.AUDIO_STEM, Format.VTT, today))
        assertEquals("John-Best-Joke.md",
            ExportFileNamer.fileName("/a/John-Best-Joke.mp4", ExportFileNamer.Scheme.AUDIO_STEM, Format.MD, today))
    }

    @Test
    fun `stem arm drops only the last extension`() {
        assertEquals("John.Best.Joke.txt",
            ExportFileNamer.fileName("/a/John.Best.Joke.mp4", ExportFileNamer.Scheme.AUDIO_STEM,
                Format.TXT, today))
    }

    @Test
    fun `stem arm keeps an extensionless name whole`() {
        assertEquals("recording-session.txt",
            ExportFileNamer.fileName("/tmp/recording-session", ExportFileNamer.Scheme.AUDIO_STEM,
                Format.TXT, today))
    }

    @Test
    fun `stem arm keeps a leading-dot name whole`() {
        assertEquals(".ogg.txt",
            ExportFileNamer.fileName("/tmp/.ogg", ExportFileNamer.Scheme.AUDIO_STEM,
                Format.TXT, today))
    }

    @Test
    fun `stem arm trims the space a trailing dot-or-space left behind`() {
        assertEquals("clip.txt",
            ExportFileNamer.fileName("/a/clip .mp4", ExportFileNamer.Scheme.AUDIO_STEM,
                Format.TXT, today))
        assertEquals("clip.txt",
            ExportFileNamer.fileName("/a/clip..mp4", ExportFileNamer.Scheme.AUDIO_STEM,
                Format.TXT, today))
    }

    @Test
    fun `stem arm rejects the degenerate dot-only stems`() {
        // "..mp4" would strip to "." (a directory name): fall back, don't emit it.
        assertNull(ExportFileNamer.fileName("/a/..mp4", ExportFileNamer.Scheme.AUDIO_STEM,
            Format.TXT, today))
        assertNull(ExportFileNamer.fileName("/a/...opus", ExportFileNamer.Scheme.AUDIO_STEM,
            Format.TXT, today))
    }

    @Test
    fun `suffix follows the format on the double-extension arms too`() {
        assertEquals("Hello.ogg_timed.txt",
            ExportFileNamer.fileName("/a/Hello.ogg", ExportFileNamer.Scheme.AUDIO_NAME, Format.TXT_TIMED, today))
        assertEquals("Hello.ogg_word.srt",
            ExportFileNamer.fileName("/a/Hello.ogg", ExportFileNamer.Scheme.AUDIO_NAME, Format.SRT_WORD, today))
        assertEquals("Hello_2026-11-06.ogg_timed.txt",
            ExportFileNamer.fileName("/a/Hello.ogg", ExportFileNamer.Scheme.AUDIO_NAME_DATE, Format.TXT_TIMED, today))
        assertEquals("Hello_2026-11-06.ogg.vtt",
            ExportFileNamer.fileName("/a/Hello.ogg", ExportFileNamer.Scheme.AUDIO_NAME_DATE, Format.VTT, today))
    }

    @Test
    fun `non-ascii and emoji names pass through the stem arm`() {
        assertEquals("Riunione ☕.txt",
            ExportFileNamer.fileName("/a/Riunione ☕.m4a", ExportFileNamer.Scheme.AUDIO_STEM,
                Format.TXT, today))
    }

    /** 255 bytes is the provider display-name floor; the base must leave room
     *  for the suffix, the extension and uniqueName's dedup counter, cut on
     *  UTF-8 bytes (never a lone surrogate). */
    @Test
    fun `over-limit ascii stems truncate by utf-8 bytes`() {
        val long = "n".repeat(300) + ".mp4"
        val name = ExportFileNamer.fileName("/a/$long", ExportFileNamer.Scheme.AUDIO_STEM,
            Format.SRT_WORD, today)!!
        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(name.endsWith("_word.srt"))
        // The cut lands exactly at the budget, not one short of it
        // (total + the 5-byte dedup reserve = the 255-byte floor).
        assertEquals(255, name.toByteArray(Charsets.UTF_8).size + 5)
    }

    @Test
    fun `over-limit emoji stems never split a surrogate pair`() {
        val long = "☕".repeat(200) + ".mp4"
        val name = ExportFileNamer.fileName("/a/$long", ExportFileNamer.Scheme.AUDIO_STEM,
            Format.TXT, today)!!
        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 255)
        name.forEach { c ->
            org.junit.Assert.assertFalse("lone surrogate in $name", c.isHighSurrogate() || c.isLowSurrogate())
        }
        assertTrue(name.endsWith(".txt"))
    }

    @Test
    fun `audio-name arm truncates the double-extension name by bytes too`() {
        val long = "n".repeat(300) + ".ogg"
        val name = ExportFileNamer.fileName("/a/$long", ExportFileNamer.Scheme.AUDIO_NAME,
            Format.TXT, today)!!
        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(name.endsWith(".ogg.txt"))
    }
}
