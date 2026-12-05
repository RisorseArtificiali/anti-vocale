package com.antivocale.app.util

import android.app.Application
import android.content.Context
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.R
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.util.SharedAudioHandler.PreCopyDurationGate
import com.antivocale.app.util.SharedAudioHandler.UriDurationProbe
import com.antivocale.app.util.SharedAudioHandler.copyToAppStorage
import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * TASK-1129: the pre-copy duration probe. It refuses BEFORE staging exactly
 * the shares the decode path would refuse AFTER staging (whole-file arm over
 * its memory ceiling; metadata-less container over the byte bound), and
 * fails toward the copy on every probe problem. The memory-derived ceiling
 * is clamped to [600s, 4h] on every device, so probe values outside that
 * window decide deterministically without mocking the memory readings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SharedAudioHandlerDurationProbeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Over the 4h clamp: refused for a non-streaming gate on any device. */
    private val overCeiling = 5L * 3600.0
    /** Under the 600s floor: accepted for any gate on any device. */
    private val subCeiling = 60.0

    /** A backend with no chunk cap and forced VAD-aligned chunking (the
     *  whole-file-always class, e.g. the llm backend with a VibeVoice model). */
    private val wholeFileGate = PreCopyDurationGate(
        forcesVadAlignedChunking = true, maxChunkDurationSeconds = null)

    /** A streaming-capable backend: the pipeline accepts every duration
     *  (TASK-1122 increment 4), so the probe must refuse nothing. */
    private val streamingGate = PreCopyDurationGate(
        forcesVadAlignedChunking = false, maxChunkDurationSeconds = 30)

    /** The copy spy: counts the bytes the handler pulled from the provider.
     *  A refusal must leave it at zero; a proceeded copy drains it. */
    private class CountingStream(content: ByteArray) : ByteArrayInputStream(content) {
        var bytesRead = 0
            private set

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }
    }

    private val payload = ByteArray(64) { it.toByte() }

    private fun shareUri(): Uri = Uri.parse("content://media.provider/recordings/meeting.m4a")

    /** Registers the copy spy on a URI whose extension resolves from the
     *  MIME type, so nothing but the copy ever reads the stream. */
    private fun registerCopySpy(uri: Uri): CountingStream =
        CountingStream(payload).also { shadowOf(context.contentResolver).registerInputStream(uri, it) }

    /** Robolectric's cursor registration wants a BaseCursor (deprecated in
     *  4.12 with no replacement); delegate the Cursor semantics to a real
     *  MatrixCursor (whose close is harmless, unlike BaseCursor's throwing
     *  default that would kill every use{}). */
    @Suppress("DEPRECATION")
    private class SizeCursor(sizeBytes: Long) : org.robolectric.fakes.BaseCursor() {
        private val cursor =
            MatrixCursor(arrayOf(OpenableColumns.SIZE)).apply { addRow(arrayOf(sizeBytes)) }

        override fun moveToFirst() = cursor.moveToFirst()
        override fun getColumnIndex(columnName: String) = cursor.getColumnIndex(columnName)
        override fun getLong(columnIndex: Int) = cursor.getLong(columnIndex)
        override fun isNull(columnIndex: Int) = cursor.isNull(columnIndex)
        override fun close() = cursor.close()
    }

    @Suppress("DEPRECATION")
    private fun registerSize(uri: Uri, sizeBytes: Long) {
        shadowOf(context.contentResolver).setCursor(uri, SizeCursor(sizeBytes))
    }

    @Test
    fun `refuses an over-ceiling duration before any byte is copied`() {
        val uri = shareUri()
        val spy = registerCopySpy(uri)

        val result = copyToAppStorage(
            context, uri, "audio/mp4", null, wholeFileGate,
        ) { UriDurationProbe.Duration(overCeiling) }

        assertTrue("expected DurationTooLong, got $result", result is SharedAudioHandler.CopyResult.DurationTooLong)
        assertEquals("the probe must refuse before staging", 0, spy.bytesRead)
    }

    @Test
    fun `the duration refusal reuses the whole-file ceiling message`() {
        val uri = shareUri()
        registerCopySpy(uri)

        val result = copyToAppStorage(
            context, uri, "audio/mp4", null, wholeFileGate,
        ) { UriDurationProbe.Duration(overCeiling) } as SharedAudioHandler.CopyResult.DurationTooLong

        assertEquals(
            context.getString(R.string.error_audio_too_long_whole_file, result.ceilingSeconds / 60),
            result.userMessage(context))
    }

    @Test
    fun `the fixed-name arm refuses before staging too`() {
        val uri = shareUri()
        val spy = registerCopySpy(uri)

        val result = copyToAppStorage(
            context, uri, null, "note.opus", wholeFileGate,
        ) { UriDurationProbe.Duration(overCeiling) }

        assertTrue(result is SharedAudioHandler.CopyResult.DurationTooLong)
        assertEquals(0, spy.bytesRead)
        val sharedDir = File(context.filesDir, "shared_audio")
        assertNull("no staged or partial file may remain", sharedDir.listFiles()?.firstOrNull())
    }

    @Test
    fun `a sub-ceiling duration proceeds to the copy`() {
        val uri = shareUri()
        val spy = registerCopySpy(uri)

        val result = copyToAppStorage(
            context, uri, "audio/mp4", null, wholeFileGate,
        ) { UriDurationProbe.Duration(subCeiling) }

        assertTrue("expected Success, got $result", result is SharedAudioHandler.CopyResult.Success)
        assertEquals(payload.size, spy.bytesRead)
    }

    @Test
    fun `an unopenable probe proceeds to the copy`() {
        val uri = shareUri()
        val spy = registerCopySpy(uri)

        val result = copyToAppStorage(
            context, uri, "audio/mp4", null, wholeFileGate,
        ) { UriDurationProbe.Unopenable }

        assertTrue("expected Success, got $result", result is SharedAudioHandler.CopyResult.Success)
        assertEquals(payload.size, spy.bytesRead)
    }

    @Test
    fun `a throwing probe proceeds to the copy`() {
        val uri = shareUri()
        val spy = registerCopySpy(uri)

        val result = copyToAppStorage(
            context, uri, "audio/mp4", null, wholeFileGate,
        ) { throw RuntimeException("provider exploded") }

        assertTrue("expected Success, got $result", result is SharedAudioHandler.CopyResult.Success)
        assertEquals(payload.size, spy.bytesRead)
    }

    @Test
    fun `refuses a metadata-less container over the byte bound before any byte is copied`() {
        val uri = shareUri()
        val spy = registerCopySpy(uri)
        registerSize(uri, AudioPreprocessor.UNKNOWN_DURATION_MAX_FILE_BYTES + 1)

        val result = copyToAppStorage(
            context, uri, "audio/mp4", null, wholeFileGate,
        ) { UriDurationProbe.NoDurationMetadata }

        assertTrue("expected FileTooLarge, got $result", result is SharedAudioHandler.CopyResult.FileTooLarge)
        assertEquals(0, spy.bytesRead)
        assertEquals(
            context.getString(R.string.error_file_too_large),
            (result as SharedAudioHandler.CopyResult.FileTooLarge).userMessage(context))
    }

    @Test
    fun `a metadata-less container within the byte bound proceeds to the copy`() {
        val uri = shareUri()
        val spy = registerCopySpy(uri)
        registerSize(uri, 100L * 1024 * 1024)

        val result = copyToAppStorage(
            context, uri, "audio/mp4", null, wholeFileGate,
        ) { UriDurationProbe.NoDurationMetadata }

        assertTrue("expected Success, got $result", result is SharedAudioHandler.CopyResult.Success)
        assertEquals(payload.size, spy.bytesRead)
    }

    @Test
    fun `a metadata-less container without a provider size proceeds to the copy`() {
        // No SIZE column from the provider: the byte bound is left to the
        // post-copy gate, never guessed.
        val uri = shareUri()
        val spy = registerCopySpy(uri)

        val result = copyToAppStorage(
            context, uri, "audio/mp4", null, wholeFileGate,
        ) { UriDurationProbe.NoDurationMetadata }

        assertTrue("expected Success, got $result", result is SharedAudioHandler.CopyResult.Success)
        assertEquals(payload.size, spy.bytesRead)
    }

    @Test
    fun `a streaming-capable gate is never refused on duration`() {
        val uri = shareUri()
        val spy = registerCopySpy(uri)
        var probeOpens = 0

        val result = copyToAppStorage(
            context, uri, "audio/mp4", null, streamingGate,
        ) {
            probeOpens++
            UriDurationProbe.Duration(100_000.0)
        }

        assertTrue("expected Success, got $result", result is SharedAudioHandler.CopyResult.Success)
        assertEquals("the streaming gate must not pay the extractor open", 0, probeOpens)
        assertEquals(payload.size, spy.bytesRead)
    }

    @Test
    fun `a streaming-capable gate is never refused on the metadata-less byte bound`() {
        val uri = shareUri()
        registerCopySpy(uri)
        registerSize(uri, 30L * 1024 * 1024 * 1024)

        val result = copyToAppStorage(
            context, uri, "audio/mp4", null, streamingGate,
        ) { UriDurationProbe.NoDurationMetadata }

        assertTrue("expected Success, got $result", result is SharedAudioHandler.CopyResult.Success)
    }

    @Test
    fun `no gate leaves the copy path unchanged`() {
        val uri = shareUri()
        val spy = registerCopySpy(uri)
        var probeOpens = 0

        val result = copyToAppStorage(
            context, uri, "audio/mp4", null, null,
        ) { probeOpens++; UriDurationProbe.Unopenable }

        assertTrue("expected Success, got $result", result is SharedAudioHandler.CopyResult.Success)
        assertEquals("unwired callers must not pay the probe", 0, probeOpens)
        assertEquals(payload.size, spy.bytesRead)
    }

    @Test
    fun `the decision refuses only strictly above the ceiling`() {
        val ceiling = 600L
        assertNull(SharedAudioHandler.preCopyRefusal(
            wholeFileGate, UriDurationProbe.Duration(600.0), null, ceiling, 800L))
        assertEquals(
            SharedAudioHandler.CopyResult.DurationTooLong(ceiling, exceedsStableCeiling = false),
            SharedAudioHandler.preCopyRefusal(
                wholeFileGate, UriDurationProbe.Duration(600.1), null, ceiling, 800L))
    }

    /**
     * The TASK-1130 terminal/retry split, stamped by the producer: a
     * duration over the RAM-derived ceiling but within the heap-only
     * (per-device constant) bound was refused only because memory was
     * tight at probe time. Recovery can admit it, so the refusal must
     * carry the retryable class, never the terminal one.
     */
    @Test
    fun `a duration over only the volatile ceiling is refused as retryable`() {
        assertEquals(
            SharedAudioHandler.CopyResult.DurationTooLong(600L, exceedsStableCeiling = false),
            SharedAudioHandler.preCopyRefusal(
                wholeFileGate, UriDurationProbe.Duration(700.0), null, 600L, 800L))
    }

    @Test
    fun `a duration over the heap-only ceiling is refused as terminal`() {
        // No RAM recovery can lift the heap-only bound: the same file is
        // refused on every later attempt, so the stamp is terminal.
        assertEquals(
            SharedAudioHandler.CopyResult.DurationTooLong(600L, exceedsStableCeiling = true),
            SharedAudioHandler.preCopyRefusal(
                wholeFileGate, UriDurationProbe.Duration(900.0), null, 600L, 800L))
    }

    @Test
    fun `an unreadable heap leaves the refusal retryable`() {
        // No heap reading means no stable bound to classify against:
        // fail open, exactly like every other unreadable memory reading.
        assertEquals(
            SharedAudioHandler.CopyResult.DurationTooLong(600L, exceedsStableCeiling = false),
            SharedAudioHandler.preCopyRefusal(
                wholeFileGate, UriDurationProbe.Duration(900.0), null, 600L, null))
    }

    @Test
    fun `terminality is the stamped class not the ceiling value`() {
        // The TASK-1130 value-equality rule (ceiling == SESSION_MAX)
        // fired only on a ~5.7GB heap, so no real device ever saw a
        // terminal duration refusal. The producer's provenance fact
        // decides now, at any ceiling value.
        assertTrue(SharedAudioHandler.CopyResult.DurationTooLong(
            600L, exceedsStableCeiling = true).isTerminalPolicyRefusal)
        assertFalse(SharedAudioHandler.CopyResult.DurationTooLong(
            com.antivocale.app.audio.AudioDurationPolicy.SESSION_MAX_SECONDS,
            exceedsStableCeiling = false).isTerminalPolicyRefusal)
    }

    @Test
    fun `a marathon refusal is stamped terminal on any device`() {
        // 5h exceeds the heap-only bound everywhere: that bound clamps to
        // SESSION_MAX_SECONDS (4h), so no heap reading can lift it past
        // the probe. Deterministic without controlling the JVM's heap.
        val uri = shareUri()
        registerCopySpy(uri)

        val result = copyToAppStorage(
            context, uri, "audio/mp4", null, wholeFileGate,
        ) { UriDurationProbe.Duration(overCeiling) } as SharedAudioHandler.CopyResult.DurationTooLong

        assertTrue("5h must classify terminal everywhere", result.exceedsStableCeiling)
        assertTrue(result.isTerminalPolicyRefusal)
    }

    /**
     * Review F1 (GH #91 class): the extractor's KEY_DURATION is exactly
     * the tag the decode path distrusts for Opus-in-Ogg (the granule wins
     * post-copy), and Telegram/WhatsApp voice notes ARE this container. An
     * over-reporting tag must not make the probe refuse a file the decode
     * path accepts: an opus audio track demotes to the metadata-less class
     * (byte-bound only, no duration refusal).
     */
    @Test
    fun `an opus audio track's extractor duration is distrusted`() {
        assertEquals(
            UriDurationProbe.NoDurationMetadata,
            SharedAudioHandler.containerProbe(
                audioMime = "audio/opus",
                audioDurationUs = overCeiling.toLong() * 1_000_000,
                hasTextSubtitleTrack = false))
    }

    @Test
    fun `every other container keeps the extractor duration`() {
        assertEquals(
            UriDurationProbe.Duration(subCeiling),
            SharedAudioHandler.containerProbe(
                audioMime = "audio/mp4",
                audioDurationUs = (subCeiling * 1_000_000).toLong(),
                hasTextSubtitleTrack = false))
    }

    /** Review F2: a container carrying a text-subtitle track stands BOTH
     *  refusals down (the cue-import arm never decodes audio). */
    @Test
    fun `a text subtitle track overrides the probe`() {
        assertEquals(
            UriDurationProbe.SubtitleTrackPresent,
            SharedAudioHandler.containerProbe(
                audioMime = "audio/mp4",
                audioDurationUs = overCeiling.toLong() * 1_000_000,
                hasTextSubtitleTrack = true))
    }

    @Test
    fun `an over-ceiling video with a subtitle track proceeds to the copy`() {
        val uri = shareUri()
        val spy = registerCopySpy(uri)

        val result = copyToAppStorage(
            context, uri, "video/mp4", null, wholeFileGate,
        ) { UriDurationProbe.SubtitleTrackPresent }

        assertTrue("expected Success, got $result", result is SharedAudioHandler.CopyResult.Success)
        assertEquals(payload.size, spy.bytesRead)
    }

    @Test
    fun `a metadata-less container over the byte bound with a subtitle track proceeds to the copy`() {
        val uri = shareUri()
        val spy = registerCopySpy(uri)
        registerSize(uri, AudioPreprocessor.UNKNOWN_DURATION_MAX_FILE_BYTES + 1)

        val result = copyToAppStorage(
            context, uri, "video/mp4", null, wholeFileGate,
        ) { UriDurationProbe.SubtitleTrackPresent }

        assertTrue("expected Success, got $result", result is SharedAudioHandler.CopyResult.Success)
        assertEquals(payload.size, spy.bytesRead)
    }
}
