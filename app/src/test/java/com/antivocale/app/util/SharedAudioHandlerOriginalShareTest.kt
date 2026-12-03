package com.antivocale.app.util

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1114 (GH #194): the original-audio share option's pure decisions.
 * [SharedAudioHandler.audioShareSource] maps a stored log path to its share
 * source, [SharedAudioHandler.audioShareDisplayName] picks the staged copy's
 * name (the provider display name passed in, resolved eagerly by the
 * caller), and [SharedAudioHandler.audioShareMime] maps extension to MIME
 * with the injected mapper and pins the known-audio and octet-stream
 * fallbacks. The reachability probe and the chooser dispatch are plumbing
 * around these; Robolectric is here only for Uri.parse.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SharedAudioHandlerOriginalShareTest {

    // audioShareSource

    @Test fun `null and blank paths are unreachable`() {
        assertTrue(SharedAudioHandler.audioShareSource(null) is SharedAudioHandler.AudioShareSource.Unreachable)
        assertTrue(SharedAudioHandler.audioShareSource("") is SharedAudioHandler.AudioShareSource.Unreachable)
        assertTrue(SharedAudioHandler.audioShareSource("   ") is SharedAudioHandler.AudioShareSource.Unreachable)
    }

    @Test fun `absolute path resolves to a local file`() {
        val source = SharedAudioHandler.audioShareSource("/storage/emulated/0/WhatsApp/note.opus")
        assertTrue(source is SharedAudioHandler.AudioShareSource.LocalFile)
        assertEquals(
            File("/storage/emulated/0/WhatsApp/note.opus"),
            (source as SharedAudioHandler.AudioShareSource.LocalFile).file)
    }

    @Test fun `content uri resolves to a uri source`() {
        val source = SharedAudioHandler.audioShareSource("content://media/external/audio/media/42")
        assertTrue(source is SharedAudioHandler.AudioShareSource.ContentUri)
        assertEquals(
            android.net.Uri.parse("content://media/external/audio/media/42"),
            (source as SharedAudioHandler.AudioShareSource.ContentUri).uri)
    }

    @Test fun `content scheme matches case-insensitively`() {
        val source = SharedAudioHandler.audioShareSource("Content://media/external/audio/media/42")
        assertTrue(source is SharedAudioHandler.AudioShareSource.ContentUri)
    }

    @Test fun `foreign schemes are unreachable`() {
        assertTrue(SharedAudioHandler.audioShareSource("https://example.com/a.m4a")
            is SharedAudioHandler.AudioShareSource.Unreachable)
        assertTrue(SharedAudioHandler.audioShareSource("file:///tmp/a.wav")
            is SharedAudioHandler.AudioShareSource.Unreachable)
    }

    // audioShareDisplayName

    @Test fun `local file names the staged copy after the file`() {
        val source = SharedAudioHandler.audioShareSource("/data/user/0/app/files/shared_audio/note.opus")
        assertEquals("note.opus", SharedAudioHandler.audioShareDisplayName(source))
    }

    @Test fun `content uri prefers the provider display name`() {
        val source = SharedAudioHandler.audioShareSource("content://media/external/audio/media/42")
        assertEquals(
            "voice.oga",
            SharedAudioHandler.audioShareDisplayName(source, providerDisplayName = "voice.oga"))
    }

    @Test fun `content uri falls back to the last path segment`() {
        val source = SharedAudioHandler.audioShareSource("content://media/external/audio/media/42")
        assertEquals(
            "42",
            SharedAudioHandler.audioShareDisplayName(source, providerDisplayName = null))
    }

    @Test fun `content uri without a name or segment falls back to a neutral word`() {
        val source = SharedAudioHandler.audioShareSource("content://media")
        assertEquals(
            "recording",
            SharedAudioHandler.audioShareDisplayName(source, providerDisplayName = null))
    }

    @Test fun `unreachable sources name the staged copy neutrally`() {
        assertEquals(
            "recording",
            SharedAudioHandler.audioShareDisplayName(SharedAudioHandler.AudioShareSource.Unreachable))
    }

    @Test fun `provider names with separators never stage outside the share dir`() {
        val source = SharedAudioHandler.audioShareSource("content://media/external/audio/media/42")
        assertEquals(
            "secret.opus",
            SharedAudioHandler.audioShareDisplayName(source, providerDisplayName = "notes/../secret.opus"))
    }

    @Test fun `names that normalize away fall back to the neutral word`() {
        val source = SharedAudioHandler.audioShareSource("content://media/external/audio/media/42")
        assertEquals("recording", SharedAudioHandler.audioShareDisplayName(source, providerDisplayName = ".."))
        assertEquals("recording", SharedAudioHandler.audioShareDisplayName(source, providerDisplayName = "  "))
    }

    // audioShareMime

    @Test fun `known extension maps through the injected mapper`() {
        // The mapper standing in for MimeTypeMap knowing the extension.
        val opusKnown: (String) -> String? = { ext -> if (ext == "opus") "audio/ogg" else null }
        assertEquals("audio/ogg", SharedAudioHandler.audioShareMime("note.opus", opusKnown))
    }

    @Test fun `unknown extension falls back to octet-stream`() {
        assertEquals(
            "application/octet-stream",
            SharedAudioHandler.audioShareMime("clip.weird", mimeFromExtension = { null }))
    }

    @Test fun `extensionless names fall back to octet-stream`() {
        assertEquals(
            "application/octet-stream",
            SharedAudioHandler.audioShareMime("recording", mimeFromExtension = { error("never consulted") }))
    }

    @Test fun `extension lookup is case-insensitive`() {
        assertEquals(
            "audio/ogg",
            SharedAudioHandler.audioShareMime("NOTE.OPUS") { ext -> if (ext == "opus") "audio/ogg" else null })
    }

    @Test fun `known audio extensions fall back to the constant map when the mapper misses`() {
        // MimeTypeMap has no entry for opus (and some ogg spellings) on
        // common devices; the honest type must still win over octet-stream.
        assertEquals(
            "audio/opus",
            SharedAudioHandler.audioShareMime("note.opus", mimeFromExtension = { null }))
        assertEquals(
            "audio/ogg",
            SharedAudioHandler.audioShareMime("clip.ogg", mimeFromExtension = { null }))
        assertEquals(
            "audio/ogg",
            SharedAudioHandler.audioShareMime("clip.oga", mimeFromExtension = { null }))
    }
}
