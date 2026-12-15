package com.antivocale.app.util

import com.antivocale.app.util.SubtitleFormatter.Format
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * GH #223 / TASK-1195 at the auto-save owner: the base-name decision.
 * A known source file name yields {stem}{suffix}.{ext} via the ONE
 * naming owner ([ExportFileNamer]); no name (null: recordings, unnamed
 * uris, the preference off, or a rejected app-generated shape) keeps the
 * legacy {source}_{timestamp}_{preview} name BYTE-FOR-BYTE.
 */
class TranscriptFileSaverSourceNameTest {

    private val legacy = "whatsapp_2026-12-15_0730_first-words.txt"

    @Test
    fun `no source name keeps the legacy base name byte for byte`() {
        assertEquals(legacy,
            TranscriptFileSaver.autoSaveBaseName(null, Format.TXT, legacy))
        assertEquals(legacy,
            TranscriptFileSaver.autoSaveBaseName("", Format.TXT, legacy))
    }

    @Test
    fun `a source name yields the stem name per format`() {
        assertEquals("John-Best-Joke.txt",
            TranscriptFileSaver.autoSaveBaseName("John-Best-Joke.mp4", Format.TXT, legacy))
        assertEquals("John-Best-Joke_timed.txt",
            TranscriptFileSaver.autoSaveBaseName("John-Best-Joke.mp4", Format.TXT_TIMED, legacy))
        assertEquals("John-Best-Joke.srt",
            TranscriptFileSaver.autoSaveBaseName("John-Best-Joke.mp4", Format.SRT, legacy))
        assertEquals("John-Best-Joke_word.srt",
            TranscriptFileSaver.autoSaveBaseName("John-Best-Joke.mp4", Format.SRT_WORD, legacy))
        assertEquals("John-Best-Joke.vtt",
            TranscriptFileSaver.autoSaveBaseName("John-Best-Joke.mp4", Format.VTT, legacy))
        assertEquals("John-Best-Joke.md",
            TranscriptFileSaver.autoSaveBaseName("John-Best-Joke.mp4", Format.MD, legacy))
    }

    @Test
    fun `the realness gate rides the same owner as the share lane`() {
        // The callers pass ExportFileNamer.realSourceName's result; a
        // sandbox-staged path degrades to null there, so the legacy name
        // must survive the whole chain untouched.
        val staged = "/data/user/0/com.antivocale.app/files/shared_audio/shared_1765773000000_a1b2c3d1.mp4"
        assertEquals(legacy,
            TranscriptFileSaver.autoSaveBaseName(
                ExportFileNamer.realSourceName(staged), Format.TXT, legacy))
    }

    @Test
    fun `a name that fits no usable stem falls back to legacy`() {
        assertEquals(legacy,
            TranscriptFileSaver.autoSaveBaseName("..mp4", Format.TXT, legacy))
    }
}
