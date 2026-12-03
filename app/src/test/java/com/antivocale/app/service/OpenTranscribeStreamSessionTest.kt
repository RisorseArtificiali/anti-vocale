package com.antivocale.app.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

/**
 * TASK-930: the openStream spooling and lifecycle core, pinned as pure JVM
 * tests (no Binder, no Robolectric). CONTRACT.md v2 "Live audio" section is
 * the spec: write takes signed 16-bit LE PCM with a filled-length semantic,
 * resamples-nothing but the SERVICE resamples (we spool a WAV so the normal
 * decode path reads it), downmixes multi-channel to mono, endOfStream
 * accepts nothing written afterwards, cancel stops accepting writes, and an
 * unbounded stream gets a documented byte bound that throws
 * IllegalStateException while leaving the stream usable for endOfStream and
 * cancel.
 */
class OpenTranscribeStreamSessionTest {

    @get:Rule
    val tmp = TemporaryFolder()

private fun readData(file: java.io.File): ByteArray =
        file.inputStream().use { input ->
            input.skip(44)
            input.readBytes()
        }

    private fun header(target: java.io.File): IntArray {
        RandomAccessFile(target, "r").use { raf ->
            val bytes = ByteArray(44)
            raf.readFully(bytes)
            fun le(offset: Int) =
                (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)
            fun les(offset: Int) =
                (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
            return intArrayOf(le(4), le(24), les(22), le(40))
        }
    }

    @Test
    fun `defaults apply - sampleRate 0 is 16000 and channels 0 is mono`() {
        val file = tmp.newFile("a.wav")
        val session = OpenTranscribeStreamSession(file, sampleRateHz = 0, channelCount = 0, maxPcmBytes = 1_000_000)
        session.write(byteArrayOf(1, 0, 2, 0), 4)
        session.endOfStream()
        val (riffField, rate, channels, dataField) = header(file)
        assertEquals(44 + 4 - 8, riffField)
        assertEquals(16000, rate)
        assertEquals(1, channels)
        assertEquals(4, dataField)
    }

    @Test
    fun `the written pcm lands little-endian in the data chunk`() {
        val file = tmp.newFile("b.wav")
        val session = OpenTranscribeStreamSession(file, 16000, 1, 1_000_000)
        session.write(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06), 6)
        session.endOfStream()
        val data = readData(file)
        assertEquals(6, data.size)
        // Byte order is preserved verbatim: the client speaks LE already.
        assertEquals(0x01, data[0].toInt() and 0xFF)
        assertEquals(0x02, data[1].toInt() and 0xFF)
        assertEquals(0x06, data[5].toInt() and 0xFF)
    }

    @Test
    fun `multi-channel input is downmixed by frame average`() {
        val file = tmp.newFile("c.wav")
        val session = OpenTranscribeStreamSession(file, 16000, 2, 1_000_000)
        // One stereo frame: left 100 (0x0064), right 200 (0x00C8) -> mono 150 (0x0096).
        session.write(byteArrayOf(0x64.toByte(), 0x00, 0xC8.toByte(), 0x00), 4)
        session.endOfStream()
        val data = readData(file)
        assertEquals(2, data.size)
        assertEquals(0x96, data[0].toInt() and 0xFF)
        assertEquals(0x00, data[1].toInt() and 0xFF)
    }

    @Test
    fun `nothing written after endOfStream is accepted`() {
        val file = tmp.newFile("d.wav")
        val session = OpenTranscribeStreamSession(file, 16000, 1, 1_000_000)
        session.write(byteArrayOf(1, 0, 2, 0), 4)
        session.endOfStream()
        session.write(byteArrayOf(9, 9, 9, 9, 9, 9), 6)
        val (_, _, _, dataField) = header(file)
        assertEquals(4, dataField)
    }

    @Test
    fun `an over-cap write throws ISE and the stream stays usable for endOfStream`() {
        val file = tmp.newFile("e.wav")
        val session = OpenTranscribeStreamSession(file, 16000, 1, maxPcmBytes = 4)
        session.write(byteArrayOf(1, 0, 2, 0), 4)
        assertThrows(IllegalStateException::class.java) {
            session.write(byteArrayOf(3, 0, 4, 0), 4)
        }
        // Still usable: endOfStream finalizes what was absorbed.
        session.endOfStream()
        val (_, _, _, dataField) = header(file)
        assertEquals(4, dataField)
    }

    @Test
    fun `write throws after the write gate closed (client death, service-side cancel)`() {
        val file = tmp.newFile("f.wav")
        val session = OpenTranscribeStreamSession(file, 16000, 1, 1_000_000, writeGate = { false })
        assertThrows(IllegalStateException::class.java) {
            session.write(byteArrayOf(1, 0), 2)
        }
    }

    @Test
    fun `endOfStream signals the awaiting finisher exactly once`() = runBlocking {
        val session = OpenTranscribeStreamSession(tmp.newFile("g.wav"), 16000, 1, 1_000_000)
        val observed = CompletableDeferred<Boolean>()
        Thread {
            runBlocking {
                observed.complete(session.awaitFinish() == true) // suspends until endOfStream
            }
        }.apply { start() }
        // Give the waiter a moment to park, then finish twice.
        Thread.sleep(50)
        assertTrue(session.endOfStream())
        assertFalse(session.endOfStream())
        assertTrue(observed.await())
    }

    @Test
    fun `cancel stops writes and wakes the awaiting finisher`() = runBlocking {
        val file = tmp.newFile("h.wav")
        val session = OpenTranscribeStreamSession(file, 16000, 1, 1_000_000)
        session.write(byteArrayOf(1, 0), 2)
        val observed = CompletableDeferred<Unit>()
        Thread {
            runBlocking { session.awaitFinish(); observed.complete(Unit) }
        }.apply { start() }
        Thread.sleep(50)
        session.cancel()
        observed.await()
        assertThrows(IllegalStateException::class.java) {
            session.write(byteArrayOf(2, 0), 2)
        }
        // endOfStream after cancel is a no-op, not a pipeline launch.
        assertFalse(session.endOfStream())
    }

    @Test
    fun `a stream with zero writes still finalizes a valid empty wav`() {
        val file = tmp.newFile("i.wav")
        val session = OpenTranscribeStreamSession(file, 44100, 1, 1_000_000)
        session.endOfStream()
        val (riffField, rate, _, dataField) = header(file)
        assertEquals(36, riffField)
        assertEquals(44100, rate)
        assertEquals(0, dataField)
    }

    @Test
    fun `a zero-write endOfStream creates and finalizes the wav`() {
        val file = File(tmp.root, "j.wav")
        val session = OpenTranscribeStreamSession(file, 8000, 2, 1_000_000)
        assertFalse("the spool file is not created until the first byte", file.exists())
        assertTrue(session.endOfStream())
        assertTrue("finalizeHeader must materialize the file for the pipeline", file.exists())
        val (riffField, rate, _, dataField) = header(file)
        assertEquals(36, riffField)
        assertEquals(8000, rate)
        assertEquals(0, dataField)
    }

    @Test
    fun `finalizeHeader is a no-op after the first call`() {
        val file = tmp.newFile("l.wav")
        val session = OpenTranscribeStreamSession(file, 16000, 1, 1_000_000)
        session.write(byteArrayOf(1, 0, 2, 0), 4)
        session.endOfStream()
        val snapshot = file.readBytes()
        session.endOfStream() // a repeat must not truncate or restamp
        assertTrue(snapshot.contentEquals(file.readBytes()))
    }

    @Test
    fun `a stereo frame split across two writes survives the boundary`() {
        val file = tmp.newFile("m.wav")
        val session = OpenTranscribeStreamSession(file, 16000, 2, 1_000_000)
        // Frame 1 (100, 200) split mid-frame: 2 of its 4 bytes now, 2 later.
        session.write(byteArrayOf(0x64.toByte(), 0x00, 0xC8.toByte()), 3)
        // Frame 2 (300, 400) plus the carried 0x00 of frame 1.
        session.write(byteArrayOf(0x00, 0x2C.toByte(), 0x01, 0x90.toByte(), 0x01), 5)
        session.endOfStream()
        val data = readData(file)
        assertEquals(4, data.size)
        assertEquals(150, ((data[1].toInt() and 0xFF) shl 8) or (data[0].toInt() and 0xFF))
        assertEquals(350, ((data[3].toInt() and 0xFF) shl 8) or (data[2].toInt() and 0xFF))
    }

    @Test
    fun `awaitFinish reports a silent client as null after the idle bound`() = runBlocking {
        // The session stamps lastActivityAt at construction with whatever
        // clock is installed THEN (the real one); a fake clock counting
        // from 0 makes the idle arithmetic "1000 - (0 - 1.7e12)" and the
        // awaiter parks for decades (the actual mechanism of the suite
        // hang in the 2026-12-02 night runs; the sibling tests only
        // survived it because endOfStream wakes them). The fake clock must
        // share the real epoch, then advance past the bound while the
        // awaiter is parked; a late advance merely costs one more park.
        val epoch = System.currentTimeMillis()
        var now = epoch
        val session = OpenTranscribeStreamSession(tmp.newFile("n.wav"), 16000, 1, 1_000_000)
        session.clock = { now }
        Thread {
            Thread.sleep(100)
            // Advance PAST the bound by a margin, never exactly to it:
            // lastActivityAt was stamped by the REAL clock a moment after
            // epoch was read, so advancing to exactly epoch + bound lands
            // the silent check at bound - epsilon, which fails forever
            // while the awaiter re-parks for epsilon each pass (the
            // 2026-12-03 worker hang: a microsecond park spin).
            now = epoch + 1000 + 5_000
        }.apply { start() }
        assertEquals(null, session.awaitFinish(1000))
    }

    @Test
    fun `a write during the idle wait resets the timer`() = runBlocking {
        val epoch = System.currentTimeMillis()
        var now = epoch
        val session = OpenTranscribeStreamSession(tmp.newFile("o.wav"), 16000, 1, 1_000_000)
        session.clock = { now }
        val finisher = kotlinx.coroutines.CompletableDeferred<Boolean?>()
        Thread {
            kotlinx.coroutines.runBlocking {
                finisher.complete(session.awaitFinish(1000))
            }
        }.apply { start() }
        Thread.sleep(50)
        now = epoch + 800 // inside the first window, resets the timer
        session.write(byteArrayOf(1, 0), 2)
        Thread.sleep(50)
        now = epoch + 1600
        session.endOfStream()
        assertEquals(true, finisher.await())
    }

    @Test
    fun `a malformed length is refused without corrupting the spool`() {
        val file = tmp.newFile("k.wav")
        val session = OpenTranscribeStreamSession(file, 16000, 1, 1_000_000)
        assertThrows(IllegalStateException::class.java) {
            session.write(byteArrayOf(1, 0, 2), 4) // length beyond the array
        }
        assertThrows(IllegalStateException::class.java) {
            session.write(byteArrayOf(1, 0), -1)
        }
        session.write(byteArrayOf(1, 0), 2)
        session.endOfStream()
        val (_, _, _, dataField) = header(file)
        assertEquals(2, dataField)
    }
}
