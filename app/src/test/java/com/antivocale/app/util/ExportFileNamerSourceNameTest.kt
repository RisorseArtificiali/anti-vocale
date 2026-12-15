package com.antivocale.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * GH #223 / TASK-1195: which stored filePaths carry a REAL source display
 * name, origin by origin (each intake's staging shape was verified in the
 * producers before this table was written):
 *
 * - share intake and History browse and the folder watch all stage through
 *   [SharedAudioHandler.copyToAppStorage]'s random arm -> "shared_<millis>_<8hex>.<ext>":
 *   app-generated, NOT a display name.
 * - voice notes stage through VoiceNoteTreeGrant.resolveToSandbox, which
 *   PRESERVES the source name behind a "voicenote_<namespace>" prefix.
 * - the share-OUT fallback constant is "recording" (SharedAudioHandler).
 * - Open Transcribe streams are deliberately OUT of the auto-save lane
 *   (the InferenceService save gate says so), so no cell exists for them.
 * - text-only rows have no path at all.
 * - benchmark rows and retranscribes carry the original real path.
 */
class ExportFileNamerSourceNameTest {

    @Test
    fun `share intake staging shape is app-generated and rejected`() {
        assertNull(ExportFileNamer.realSourceName(
            "/data/user/0/com.antivocale.app/files/shared_audio/shared_1765773000000_a1b2c3d1.mp4"))
        assertNull(ExportFileNamer.realSourceName(
            "/data/user/0/com.antivocale.app/files/shared_audio/shared_1765773000000_a1b2c3d1"))
    }

    @Test
    fun `browse intake stages with the same sandbox shape`() {
        assertNull(ExportFileNamer.realSourceName(
            "/storage/emulated/0/Android/data/com.antivocale.app/files/shared_audio/shared_1765773000123_9f8e7d6c.opus"))
    }

    @Test
    fun `watched folder rows stage with the same sandbox shape`() {
        assertNull(ExportFileNamer.realSourceName(
            "/data/user/0/com.antivocale.app/files/shared_audio/shared_1765773000456_11223344.m4a"))
    }

    @Test
    fun `whatsapp voice notes keep the PTT name behind the sandbox prefix`() {
        assertEquals("PTT-20261215-WA0000.opus", ExportFileNamer.realSourceName(
            "/data/user/0/com.antivocale.app/files/shared_audio/voicenote_PTT-20261215-WA0000.opus"))
    }

    @Test
    fun `business voice notes strip the w4b namespace too`() {
        assertEquals("PTT-20261215-WA0007.opus", ExportFileNamer.realSourceName(
            "/data/user/0/com.antivocale.app/files/shared_audio/voicenote_w4b_PTT-20261215-WA0007.opus"))
    }

    @Test
    fun `watched-folder voice notes strip the watched namespace`() {
        assertEquals("memo-call.opus", ExportFileNamer.realSourceName(
            "/data/user/0/com.antivocale.app/files/shared_audio/voicenote_watched_memo-call.opus"))
    }

    @Test
    fun `the share-out fallback constant is not a real name`() {
        assertNull(ExportFileNamer.realSourceName("/cache/share/recording"))
        assertNull(ExportFileNamer.realSourceName("/cache/share/recording.m4a"))
    }

    @Test
    fun `an in-app recording fallback name is not a real source name`() {
        // No in-app recorder ships today; the guard exists so a future one
        // (or the fallback constant in any lane) can never stage a name.
        assertNull(ExportFileNamer.realSourceName("/cache/share/recording.wav"))
    }

    @Test
    fun `text-only rows have no path and no name`() {
        assertNull(ExportFileNamer.realSourceName(null))
        assertNull(ExportFileNamer.realSourceName(""))
        assertNull(ExportFileNamer.realSourceName("   "))
    }

    @Test
    fun `benchmark and retranscribe rows carry the real path through`() {
        assertEquals("eval-sample-7.wav", ExportFileNamer.realSourceName(
            "/sdcard/anti-vocale-eval/eval-sample-7.wav"))
        assertEquals("John-Best-Joke.mp4", ExportFileNamer.realSourceName(
            "/storage/emulated/0/Download/John-Best-Joke.mp4"))
    }

    @Test
    fun `windows-style separators reduce to the last segment`() {
        assertEquals("note.wav", ExportFileNamer.realSourceName("C:\\Users\\x\\note.wav"))
    }

    @Test
    fun `a malformed voicenote row yields null, not a degenerate stem`() {
        assertNull(ExportFileNamer.realSourceName("/x/voicenote_"))
        assertNull(ExportFileNamer.realSourceName("/x/voicenote_w4b_"))
    }

    // ---- GH #223 (TASK-1195): the share lane's stem helper. ----

    @Test
    fun `share stem helper names the file when the row has a real audio name`() {
        assertEquals("PTT-20261215-WA0000.srt", ExportFileNamer.shareStemFileName(
            "/data/user/0/com.antivocale.app/files/shared_audio/voicenote_PTT-20261215-WA0000.opus",
            com.antivocale.app.util.SubtitleFormatter.Format.SRT))
        assertEquals("John-Best-Joke_timed.txt", ExportFileNamer.shareStemFileName(
            "/storage/emulated/0/Download/John-Best-Joke.mp4",
            com.antivocale.app.util.SubtitleFormatter.Format.TXT_TIMED))
    }

    @Test
    fun `share stem helper yields null on sandbox-staged rows so they keep their naming`() {
        assertNull(ExportFileNamer.shareStemFileName(
            "/data/user/0/com.antivocale.app/files/shared_audio/shared_1765773000000_a1b2c3d1.mp4",
            com.antivocale.app.util.SubtitleFormatter.Format.SRT))
        assertNull(ExportFileNamer.shareStemFileName(null,
            com.antivocale.app.util.SubtitleFormatter.Format.SRT))
    }
}
