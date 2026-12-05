package com.antivocale.app.audio

import java.io.File
import java.io.RandomAccessFile

/**
 * TASK-1122 increment 4: the ONE Ogg page fixture, shared by
 * OggGranuleDurationTest and AudioPreprocessorTest (the duration-gate
 * tests). One copy of the byte layout: buildPage's KDoc records that the
 * older bare-27 fixture validated an off-by-one the real files exposed,
 * so two independent builders would silently drift and each could
 * validate a wrong page shape.
 */
internal object OggTestPages {

    /** Builds a page with real structure: 27-byte header, lacing table, then
     *  the payload, so the OpusHead magic lands at 27 + segments (28 for the
     *  standard single-segment first page). The old fixture wrote the magic
     *  at a bare 27 and so validated the off-by-one the real files exposed. */
    fun buildPage(granule: Long, lacing: ByteArray, payload: ByteArray): ByteArray {
        val page = ByteArray(27 + lacing.size + payload.size)
        "OggS".toByteArray().copyInto(page, 0)
        page[4] = 0
        page[5] = 0
        for (i in 0 until 8) {
            page[6 + i] = (granule ushr (i * 8)).toByte()
        }
        page[26] = lacing.size.toByte()
        lacing.copyInto(page, 27)
        payload.copyInto(page, 27 + lacing.size)
        return page
    }

    fun oggPage(granule: Long, withOpusHead: Boolean = false): ByteArray {
        val payload = if (withOpusHead) "OpusHead".toByteArray() + ByteArray(11) else ByteArray(0)
        val lacing = if (withOpusHead) byteArrayOf(19) else ByteArray(0)
        return buildPage(granule, lacing, payload)
    }

    /** Writes pages for [granules] to a fresh file in [dir], the first page
     *  carrying the OpusHead. The granule duration test's multi-page shape
     *  and the preprocessor tests' two-page fixtures both reduce to it. */
    fun writeOgg(dir: File, name: String, vararg granules: Long): File {
        val file = File(dir, name)
        RandomAccessFile(file, "rw").use { raf ->
            granules.forEachIndexed { index, g ->
                raf.write(oggPage(g, withOpusHead = index == 0))
            }
        }
        return file
    }
}
