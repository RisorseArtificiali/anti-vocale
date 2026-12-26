package com.antivocale.app.transcription

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * TASK-1164 slice 1: the structural probe of a .litertlm container.
 *
 * A Speech2Text bundle (the Cohere/whisper exports) cannot ride the
 * LiteRT-LM engine, and until now the app detected one only through
 * litertlm's init exception wording ("LlmMetadata not found"). This
 * reader answers the same question from the container's own header:
 * does it declare a Speech2TextMetadataProto section and NO
 * LlmMetadataProto one? The conjunction matters (review round, slice
 * 1): the exec lane serves exactly the containers the engine rejects
 * for the missing LlmMetadata, so a container that also declares
 * LlmMetadata (a hypothetical future engine-served audio export, or a
 * both-sections multimodal container) stays engine-served and the
 * probe can never take a working engine container away from its lane.
 *
 * Format facts, verified against the LiteRT-LM source at v0.21.0 (the
 * version this app ships, gradle/libs.versions.toml):
 *  - schema/core/litertlm_header.h: bytes [0,8) are the magic
 *    "LITERTLM"; [8,20) the major/minor/patch file-format versions
 *    (u32 each); [20,24) padding; [24,32) the header end offset
 *    (little-endian u64, one past the last header byte). The
 *    LiteRTLMMetaData FlatBuffer occupies [32, headerEnd) and, with the
 *    prefix, must fit in the first 16 KiB block of the file.
 *  - schema/core/litertlm_header_schema.fbs: root table
 *    LiteRTLMMetaData { system_metadata (field 0), section_metadata
 *    (field 1) }; SectionMetadata { objects:[SectionObject] (field 0) };
 *    SectionObject { items (0), begin_offset (1), end_offset (2),
 *    data_type (3) }; AnySectionDataType.Speech2TextMetadataProto = 11.
 *    The litert-community VibeVoice/Gemma exports carry LlmMetadataProto
 *    sections instead, so they answer false and keep the engine path.
 *
 * Every offset is bounds-checked against the bytes actually read and
 * the section walk is capped, so malformed, truncated or hostile input
 * answers false without throwing and without any unbounded loop. No
 * FlatBuffers runtime dependency: this walks the three table levels
 * (root -> section_metadata -> objects vector) by hand.
 */
object LitertlmHeaderProbe {

    private const val PREFIX_BYTES = 32
    private const val HEADER_END_OFFSET = 24L

    /** The format's own bound: prefix + header fit the first 16 KiB
     *  block (litertlm_header.h, kLitertlmBlockSizeBytes). */
    private const val BLOCK_BYTES = 16 * 1024

    /** The observed s2t header is 8 KiB-scale; 256 sections is an order
     *  of magnitude above any real bundle and bounds the walk. A header
     *  claiming more is treated as unreadable (false), and the
     *  DETECTION_MARKER fallback in LlmManager still routes. */
    private const val MAX_SECTIONS = 256

    private const val SPEECH_2_TEXT_METADATA_PROTO = 11
    private const val LLM_METADATA_PROTO = 5

    // Field ids per litertlm_header_schema.fbs.
    private const val FIELD_SECTION_METADATA = 1
    private const val FIELD_OBJECTS = 0
    private const val FIELD_DATA_TYPE = 3

    private val MAGIC = "LITERTLM".toByteArray(Charsets.US_ASCII)

    /**
     * Reads only the leading block of [file] and answers whether the
     * container is a Speech2Text bundle: a Speech2TextMetadataProto
     * section and no LlmMetadataProto one. Missing, unreadable or
     * malformed input answers false.
     */
    fun hasSpeech2TextSection(file: File): Boolean {
        val length = file.length()
        if (length < PREFIX_BYTES) {
            return false
        }
        val readLen = minOf(length, BLOCK_BYTES.toLong()).toInt()
        val block = ByteArray(readLen)
        return try {
            RandomAccessFile(file, "r").use { it.readFully(block) }
            hasSpeech2TextSection(block)
        } catch (e: IOException) {
            false
        }
    }

    /**
     * Same answer over the file's leading bytes ([leadingBytes] holds at
     * least the prefix; the header must fit inside what was read).
     */
    fun hasSpeech2TextSection(leadingBytes: ByteArray): Boolean {
        if (leadingBytes.size < PREFIX_BYTES) {
            return false
        }
        for (i in MAGIC.indices) {
            if (leadingBytes[i] != MAGIC[i]) {
                return false
            }
        }
        // Unsigned LE; only ever compared against small bounds, so a
        // high-bit value cannot masquerade as a valid header end.
        val headerEnd = readUInt64(leadingBytes, HEADER_END_OFFSET) ?: return false
        if (headerEnd < PREFIX_BYTES || headerEnd > leadingBytes.size) {
            return false
        }
        val buffer = leadingBytes.copyOfRange(PREFIX_BYTES, headerEnd.toInt())
        return runCatching { isSpeech2TextBundle(buffer) }.getOrDefault(false)
    }

    /**
     * Walks root -> section_metadata -> objects -> data_type. True only
     * for a Speech2Text section with no LlmMetadata section anywhere in
     * the list (see the class KDoc for why the conjunction is the safe
     * direction).
     */
    private fun isSpeech2TextBundle(buffer: ByteArray): Boolean {
        val rootTable = uOffsetTarget(buffer, 0L) ?: return false
        val sectionMetadataSlot =
            fieldPos(buffer, rootTable, FIELD_SECTION_METADATA) ?: return false
        val sectionMetadataTable = uOffsetTarget(buffer, sectionMetadataSlot) ?: return false
        val vectorSlot =
            fieldPos(buffer, sectionMetadataTable, FIELD_OBJECTS) ?: return false
        val vectorPos = uOffsetTarget(buffer, vectorSlot) ?: return false
        val count = readUInt32(buffer, vectorPos) ?: return false
        if (count > MAX_SECTIONS || vectorPos + 4 + count * 4 > buffer.size) {
            return false
        }
        var sawSpeech2Text = false
        var sawLlmMetadata = false
        for (i in 0 until count) {
            val sectionTable = uOffsetTarget(buffer, vectorPos + 4 + i * 4) ?: continue
            val dataTypePos = fieldPos(buffer, sectionTable, FIELD_DATA_TYPE) ?: continue
            when (readUInt8(buffer, dataTypePos)) {
                SPEECH_2_TEXT_METADATA_PROTO -> sawSpeech2Text = true
                LLM_METADATA_PROTO -> sawLlmMetadata = true
            }
        }
        return sawSpeech2Text && !sawLlmMetadata
    }

    /**
     * Position of [fieldId]'s storage inside the table at [tablePos], or
     * null when absent or when any vtable geometry violates the buffer.
     */
    private fun fieldPos(buffer: ByteArray, tablePos: Long, fieldId: Int): Long? {
        val soffset = readInt32(buffer, tablePos) ?: return null
        val vtablePos = tablePos - soffset
        if (vtablePos < 0 || vtablePos + 4 > buffer.size) {
            return null
        }
        val vtableSize = readUInt16(buffer, vtablePos) ?: return null
        if (vtableSize < 4 || vtableSize and 1 != 0 || vtablePos + vtableSize > buffer.size) {
            return null
        }
        val entryPos = vtablePos + 4 + 2L * fieldId
        if (entryPos + 2 > vtablePos + vtableSize) {
            return null
        }
        val fieldOffset = readUInt16(buffer, entryPos) ?: return null
        if (fieldOffset == 0) {
            return null
        }
        val pos = tablePos + fieldOffset
        return if (pos in 0 until buffer.size) pos else null
    }

    /** Resolves the uoffset stored at [slotPos] to its target position. */
    private fun uOffsetTarget(buffer: ByteArray, slotPos: Long): Long? {
        val target = slotPos + (readUInt32(buffer, slotPos) ?: return null)
        return if (target in 0..buffer.size - 4L) target else null
    }

    private fun readUInt8(buffer: ByteArray, pos: Long): Int? =
        if (pos in 0 until buffer.size) buffer[pos.toInt()].toInt() and 0xFF else null

    private fun readUInt16(buffer: ByteArray, pos: Long): Int? {
        if (pos < 0 || pos + 2 > buffer.size) {
            return null
        }
        val p = pos.toInt()
        return (buffer[p].toInt() and 0xFF) or
            ((buffer[p + 1].toInt() and 0xFF) shl 8)
    }

    private fun readUInt32(buffer: ByteArray, pos: Long): Long? {
        if (pos < 0 || pos + 4 > buffer.size) {
            return null
        }
        var value = 0L
        for (i in 3 downTo 0) {
            value = (value shl 8) or (buffer[pos.toInt() + i].toLong() and 0xFF)
        }
        return value
    }

    private fun readInt32(buffer: ByteArray, pos: Long): Long? {
        val raw = readUInt32(buffer, pos) ?: return null
        return if (raw >= 1L shl 31) raw - (1L shl 32) else raw
    }

    private fun readUInt64(buffer: ByteArray, pos: Long): Long? {
        if (pos < 0 || pos + 8 > buffer.size) {
            return null
        }
        var value = 0L
        for (i in 7 downTo 0) {
            value = (value shl 8) or (buffer[(pos + i).toInt()].toLong() and 0xFF)
        }
        return value
    }
}
