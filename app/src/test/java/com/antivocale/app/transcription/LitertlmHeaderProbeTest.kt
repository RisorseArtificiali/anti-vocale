package com.antivocale.app.transcription

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * TASK-1164 slice 1: JVM tests for the structural header probe. Every
 * input is a synthetic container built by hand below, encoding the wire
 * format the reader must walk (the 32-byte prefix verified against
 * LiteRT-LM v0.21.0's litertlm_header.h, and the FlatBuffers layout of
 * litertlm_header_schema.fbs: root table -> section_metadata ->
 * objects vector -> per-section data_type). The builder writes the
 * format per its spec, not as the inverse of the reader, so a mirrored
 * bug in the reader cannot hide.
 */
class LitertlmHeaderProbeTest {

    @get:Rule val tmp = TemporaryFolder()

    // ------------------------------------------------------------------
    // The format's happy paths.
    // ------------------------------------------------------------------

    @Test
    fun `a section typed Speech2TextMetadataProto answers true`() {
        // The Cohere/whisper shape: tokenizer, tflite model, s2t metadata.
        val h = header(listOf(SP_TOKENIZER, TF_LITE_MODEL, SPEECH_2_TEXT))
        assertTrue(LitertlmHeaderProbe.hasSpeech2TextSection(block(h)))
    }

    @Test
    fun `the speech2text id answers true in a longer list`() {
        val h = header(listOf(NONE, TF_LITE_MODEL, SP_TOKENIZER, SPEECH_2_TEXT, TF_LITE_WEIGHTS))
        assertTrue(LitertlmHeaderProbe.hasSpeech2TextSection(block(h)))
    }

    @Test
    fun `an llm-shaped container answers false`() {
        // The Gemma/VibeVoice shape: LlmMetadataProto, tokenizer, model.
        val h = header(listOf(LLM_METADATA, SP_TOKENIZER, TF_LITE_MODEL))
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(block(h)))
    }

    @Test
    fun `a container declaring both speech2text and llm sections answers false`() {
        // Review round, slice 1: the engine serves whatever carries
        // LlmMetadata, so a both-sections container must stay on the
        // engine path; the probe keys on speech2text WITHOUT llm.
        val h = header(listOf(SPEECH_2_TEXT, TF_LITE_MODEL, LLM_METADATA))
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(block(h)))
    }

    @Test
    fun `a text2speech container answers false`() {
        val h = header(listOf(TEXT_2_SPEECH, TF_LITE_MODEL))
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(block(h)))
    }

    @Test
    fun `a container with no sections answers false`() {
        val h = header(emptyList())
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(block(h)))
    }

    @Test
    fun `a container without the section_metadata field answers false`() {
        val h = header(listOf(SPEECH_2_TEXT), withSectionMetadata = false)
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(block(h)))
    }

    @Test
    fun `the last known id (any2any) answers false`() {
        val h = header(listOf(ANY_2_ANY))
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(block(h)))
    }

    // ------------------------------------------------------------------
    // Malformed, truncated and hostile inputs: false, never a throw.
    // ------------------------------------------------------------------

    @Test
    fun `truncated header answers false`() {
        val h = header(listOf(SPEECH_2_TEXT))
        val whole = block(h)
        // Cut mid-flatbuffer: the claimed header end is now past the read.
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(whole.copyOf(40)))
    }

    @Test
    fun `wrong magic answers false`() {
        val h = header(listOf(SPEECH_2_TEXT))
        val b = block(h)
        b[0] = 'X'.code.toByte()
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(b))
    }

    @Test
    fun `header end beyond the read block answers false`() {
        val h = header(listOf(SPEECH_2_TEXT))
        val b = block(h, headerEnd = 1L shl 20)
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(b))
    }

    @Test
    fun `header end below the prefix answers false`() {
        val h = header(listOf(SPEECH_2_TEXT))
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(block(h, headerEnd = 16)))
    }

    @Test
    fun `vtable pushed before the buffer answers false`() {
        val h = header(listOf(SPEECH_2_TEXT))
        // soffset = table - vtable; inflating it moves the vtable start
        // out of the buffer entirely.
        patch32(h.fb, h.rootTable, (h.rootTable - h.rootVt + 4096).toLong())
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(block(h)))
    }

    @Test
    fun `vtable with a short size answers false`() {
        val h = header(listOf(SPEECH_2_TEXT))
        patch16(h.fb, h.rootVt, 3)
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(block(h)))
    }

    @Test
    fun `element offset beyond the buffer is skipped and answers false`() {
        val h = header(listOf(SPEECH_2_TEXT))
        patch32(h.fb, h.elemSlots[0], 0x7FFFFFF0L)
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(block(h)))
    }

    @Test
    fun `element offset beyond the buffer cannot mask a real section`() {
        val h = header(listOf(TF_LITE_MODEL, SPEECH_2_TEXT))
        patch32(h.fb, h.elemSlots[0], 0x7FFFFFF0L)
        assertTrue(LitertlmHeaderProbe.hasSpeech2TextSection(block(h)))
    }

    @Test
    fun `section count beyond the cap answers false`() {
        val h = header(listOf(SPEECH_2_TEXT))
        patch32(h.fb, h.vector, 0xFFFF)
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(block(h)))
    }

    @Test
    fun `a block shorter than the prefix answers false`() {
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(ByteArray(17)))
    }

    @Test
    fun `an empty block answers false`() {
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(ByteArray(0)))
    }

    @Test
    fun `random bytes never throw`() {
        val noise = java.util.Random(42).let { r ->
            ByteArray(256) { r.nextInt().toByte() }
        }
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(noise))
    }

    // ------------------------------------------------------------------
    // The File overload reads only the leading block of a real file.
    // ------------------------------------------------------------------

    @Test
    fun `the file overload reads a padded container`() {
        val h = header(listOf(SPEECH_2_TEXT))
        val f = tmp.newFile("cohere.litertlm")
        f.writeBytes(block(h) + ByteArray(48 * 1024))
        assertTrue(LitertlmHeaderProbe.hasSpeech2TextSection(f))
    }

    @Test
    fun `the file overload answers false on a stub file`() {
        val f = tmp.newFile("stub.litertlm")
        f.writeBytes("stub-bundle-bytes".toByteArray())
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(f))
    }

    @Test
    fun `the file overload answers false on a missing file`() {
        assertFalse(LitertlmHeaderProbe.hasSpeech2TextSection(File(tmp.newFolder(), "nope.litertlm")))
    }

    // ------------------------------------------------------------------
    // AnySectionDataType ids as verified at LiteRT-LM v0.21.0.
    // ------------------------------------------------------------------
    private companion object {
        const val NONE = 0
        const val SP_TOKENIZER = 4
        const val TF_LITE_MODEL = 3
        const val TF_LITE_WEIGHTS = 7
        const val LLM_METADATA = 5
        const val TEXT_2_SPEECH = 10
        const val SPEECH_2_TEXT = 11
        const val ANY_2_ANY = 13

        const val PREFIX_BYTES = 32
    }

    /**
     * The assembled positions a corrupting test needs, plus the raw
     * flatbuffer bytes (patch BEFORE calling [block]).
     */
    private class Header(
        val fb: ByteArray,
        val rootVt: Int,
        val rootTable: Int,
        val vector: Int,
        val elemSlots: List<Int>,
    )

    /**
     * Hand-encoder of the wire layout: little-endian scalars, forward
     * uoffsets (value = target - own position), soffset = table - vtable.
     * Layout: root uoffset, root vtable+table, SectionMetadata
     * vtable+table, objects vector, one shared SectionObject vtable,
     * then each SectionObject table (begin u64, end u64, data_type u8).
     */
    private fun header(sectionTypes: List<Int>, withSectionMetadata: Boolean = true): Header {
        val b = Bytes()
        val rootOffsetSlot = b.u32(0)
        val rootVt = b.u16(8); b.u16(8) // vtable size, table size
        b.u16(0) // field 0 (system_metadata): absent
        val rootF1 = b.u16(0) // field 1 (section_metadata): offset in table
        val rootTable = b.u32(0) // soffset to root vtable
        val rootSlot = b.u32(0) // uoffset to SectionMetadata table

        val secVt = b.u16(6); b.u16(8)
        val secF0 = b.u16(0)
        b.align4()
        val secTable = b.u32(0)
        val secSlot = b.u32(0)

        val vector = b.u32(sectionTypes.size.toLong())
        val elemSlots = sectionTypes.map { b.u32(0) }

        val objVt = b.u16(12); b.u16(24)
        b.u16(0) // items: absent
        b.u16(4) // begin_offset at table+4
        b.u16(12) // end_offset at table+12
        b.u16(20) // data_type at table+20
        b.align4()
        val tables = sectionTypes.map { t ->
            val so = b.u32(0)
            b.u64(0L) // begin_offset
            b.u64(1L shl 20) // end_offset, 1MiB into the payload
            b.u8(t) // data_type
            so
        }

        b.patch32(rootOffsetSlot, rootTable.toLong())
        b.patch16(rootF1, if (withSectionMetadata) 4 else 0)
        b.patch32(rootTable, (rootTable - rootVt).toLong())
        if (withSectionMetadata) b.patch32(rootSlot, (secTable - rootSlot).toLong())
        b.patch16(secF0, 4)
        b.patch32(secTable, (secTable - secVt).toLong())
        b.patch32(secSlot, (vector - secSlot).toLong())
        elemSlots.forEachIndexed { i, slot -> b.patch32(slot, (tables[i] - slot).toLong()) }
        tables.forEach { t -> b.patch32(t, (t - objVt).toLong()) }

        return Header(b.bytes(), rootVt, rootTable, vector, elemSlots)
    }

    /** Prepends the 32-byte prefix (magic, versions 1.9.0, header end). */
    private fun block(h: Header, headerEnd: Long = -1L): ByteArray {
        val fb = h.fb
        val end = if (headerEnd < 0) PREFIX_BYTES + fb.size.toLong() else headerEnd
        val out = ByteArray(PREFIX_BYTES + fb.size)
        "LITERTLM".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        out[8] = 1 // major
        out[12] = 9 // minor
        out[16] = 0 // patch
        var v = end
        for (i in 0 until 8) {
            out[24 + i] = (v and 0xFF).toByte()
            v = v shr 8
        }
        fb.copyInto(out, PREFIX_BYTES)
        return out
    }

    private fun patch16(dst: ByteArray, at: Int, v: Int) {
        dst[at] = v.toByte()
        dst[at + 1] = (v shr 8).toByte()
    }

    private fun patch32(dst: ByteArray, at: Int, v: Long) {
        for (i in 0 until 4) {
            dst[at + i] = ((v shr (8 * i)) and 0xFF).toByte()
        }
    }

    /** Growing little-endian byte buffer with absolute patches. */
    private class Bytes {
        private var data = ByteArray(128)
        private var len = 0

        fun bytes(): ByteArray = data.copyOf(len)

        private fun ensure(n: Int) {
            if (len + n > data.size) {
                data = data.copyOf(maxOf(data.size * 2, len + n))
            }
        }

        fun align4() {
            while (len % 4 != 0) u8(0)
        }

        fun u8(v: Int): Int {
            ensure(1)
            val at = len
            data[at] = v.toByte()
            len = at + 1
            return at
        }

        fun u16(v: Int): Int {
            ensure(2)
            val at = len
            data[at] = v.toByte()
            data[at + 1] = (v shr 8).toByte()
            len = at + 2
            return at
        }

        fun u32(v: Long): Int {
            ensure(4)
            val at = len
            for (i in 0 until 4) {
                data[at + i] = ((v shr (8 * i)) and 0xFF).toByte()
            }
            len = at + 4
            return at
        }

        fun u64(v: Long): Int {
            ensure(8)
            val at = len
            for (i in 0 until 8) {
                data[at + i] = ((v shr (8 * i)) and 0xFF).toByte()
            }
            len = at + 8
            return at
        }

        fun patch16(at: Int, v: Int) {
            data[at] = v.toByte()
            data[at + 1] = (v shr 8).toByte()
        }

        fun patch32(at: Int, v: Long) {
            for (i in 0 until 4) {
                data[at + i] = ((v shr (8 * i)) and 0xFF).toByte()
            }
        }
    }
}
