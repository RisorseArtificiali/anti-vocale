package com.antivocale.app.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * TASK-1041: packet-level remux of a resume region into segment containers
 * (MediaExtractor/MediaMuxer container copy: no decode, seconds of work for
 * a multi-hour file). Each segment of a [SegmentedResume.Plan] becomes one
 * audio file the existing decoder opens from its own zero; the discard of
 * the overlap head is the decoder's own proven skip arithmetic
 * (prepareAudioStream's startOffsetSamples), so the remuxer never touches
 * samples - it copies packets verbatim and preserves the codec-specific
 * config the muxer needs.
 *
 * Per-format disposition (AC #3, the full table in
 * [SegmentedResume.remuxSupported]): aac/m4a and mp3 remux into MP4; opus
 * into OGG on API 29+ (minSdk 26 falls back below); audio/raw (wav) and
 * everything else are refused here and fall back to decode-and-discard,
 * wav deliberately (no codec decode to skip: the old path costs IO seconds,
 * not codec minutes, and the extractor exposes no packet-exact block grid
 * for a remux). Any muxer or extractor failure is a per-run fallback, never
 * an error: OEM muxer quirks (MP3-in-MP4 in particular are
 * version-dependent) downgrade the resume to the current path with a log
 * line, which is the old behavior.
 */
class SegmentRemuxer {

    data class RemuxedSegments(val segments: List<File>)

    /**
     * Probes [inputPath] for a remuxable fixed-frame audio track: the MIME,
     * the decoder's input sample rate, and the frame-grid constant. Null
     * (with the reason logged) when the format takes the fallback path.
     */
    data class TrackProbe(val mime: String, val sampleRate: Int, val frameSamples: Int)

    fun probe(inputPath: String): TrackProbe? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(inputPath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("audio/")) continue
                if (!SegmentedResume.remuxSupported(mime, Build.VERSION.SDK_INT)) return null
                val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val frameSamples = SegmentedResume.frameSamplesFor(mime, sampleRate) ?: return null
                return TrackProbe(mime, sampleRate, frameSamples)
            }
            return null
        } catch (e: Exception) {
            Log.w(TAG, "Segment remux probe failed for $inputPath; falling back to decode-and-discard", e)
            return null
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    /**
     * Remuxes every segment of [plan] into fresh containers under
     * [workspaceDir]. Returns null when any segment fails: the caller then
     * falls back to the whole-file decode-and-discard path for this resume,
     * deleting the workspace. Packets are copied by linear skip (demux-only
     * reads; seekTo is deliberately not trusted, the GH #91 lesson).
     * [cancelCheck] (the owning coroutine's active flag) aborts with
     * nothing written remaining useful.
     */
    fun remux(
        inputPath: String,
        plan: SegmentedResume.Plan,
        track: TrackProbe,
        workspaceDir: File,
        cancelCheck: () -> Boolean,
    ): RemuxedSegments? {
        val files = mutableListOf<File>()
        for ((index, segment) in plan.segments.withIndex()) {
            if (cancelCheck()) return null.also { files.forEach { f -> f.delete() } }
            val file = File(workspaceDir, "segment_%03d.%s".format(index, containerSuffix(track.mime)))
            // A FRESH extractor per segment (review 2026-12-02): a shared
            // forward-only extractor cannot restart its packet walk, so
            // segment 2..N would read where segment 1 stopped; and seekTo is
            // not trusted to land on packet zero (the GH #91 lesson). The
            // open cost is demux-only and paid once per ~10-minute segment.
            val remuxed = try {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(inputPath)
                    val trackIndex = (0 until extractor.trackCount).firstOrNull {
                        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                    } ?: return null.also { files.forEach { f -> f.delete() } }
                    extractor.selectTrack(trackIndex)
                    remuxOneSegment(extractor, trackIndex, extractor.getTrackFormat(trackIndex), segment, file)
                } finally {
                    try { extractor.release() } catch (_: Exception) {}
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: InterruptedException) {
                // AudioPreprocessor.cancelAll's interruption: abort, not
                // fallback.
                Thread.currentThread().interrupt()
                throw kotlinx.coroutines.CancellationException("segment remux interrupted")
            } catch (e: Exception) {
                Log.w(TAG, "Segment remux failed; falling back to decode-and-discard", e)
                null
            }
            remuxed ?: return null.also { files.forEach { f -> f.delete() } }
            files.add(remuxed)
        }
        return RemuxedSegments(files)
    }

    /**
     * One segment: skip [SegmentedResume.Segment.decodeStartFrame] packets
     * (readSampleData + advance without decode), copy until
     * [SegmentedResume.Segment.decodeEndFrameExclusive] or EOS, whichever
     * first. The sample flags ride the BufferInfo so sync-frame marks reach
     * the muxer.
     */
    private fun remuxOneSegment(
        extractor: MediaExtractor,
        trackIndex: Int,
        format: MediaFormat,
        segment: SegmentedResume.Segment,
        outFile: File,
    ): File? {
        if (outFile.exists()) outFile.delete()
        val muxerFormat = muxerFormatFor(format.getString(MediaFormat.KEY_MIME) ?: return null)
        val muxer = MediaMuxer(outFile.absolutePath, muxerFormat)
        try {
            val outTrack = muxer.addTrack(format)
            muxer.start()
            val info = MediaCodec.BufferInfo()
            var packetIndex = 0L
            val skipTo = segment.decodeStartFrame
            val endExclusive = segment.decodeEndFrameExclusive
            while (true) {
                if (endExclusive != Long.MAX_VALUE && packetIndex >= endExclusive) break
                // Skipped packets pay only advance(): demux iteration, no
                // buffer copy. Each segment's skip re-walks from packet
                // zero (segments overlap by the ~30s head, so a single
                // pass would need a packet ring); the device leg (AC #6)
                // measures this demux cost - it is read-only iteration,
                // not decode.
                val copying = packetIndex >= skipTo
                val size = if (copying) extractor.readSampleData(READ_BUFFER, 0) else 1
                if (size < 0) break
                if (copying) {
                    info.set(0, size, extractor.sampleTime, sampleFlagsToCodecFlags(extractor.sampleFlags))
                    // Throws on failure; reaching here is success.
                    muxer.writeSampleData(outTrack, READ_BUFFER, info)
                }
                packetIndex++
                if (!extractor.advance()) break
            }
            muxer.stop()
            return if (packetIndex > skipTo) outFile else null.also { outFile.delete() }
        } catch (e: Exception) {
            Log.w(TAG, "Segment remux of $outFile failed; the run falls back", e)
            outFile.delete()
            return null
        } finally {
            try { muxer.release() } catch (_: Exception) {}
        }
    }

    private fun sampleFlagsToCodecFlags(extractorFlags: Int): Int =
        if (extractorFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
            MediaCodec.BUFFER_FLAG_KEY_FRAME
        } else 0

    private fun muxerFormatFor(mime: String): Int = when (mime) {
        "audio/opus" -> MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
        else -> MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
    }

    private fun containerSuffix(mime: String): String = if (mime == "audio/opus") "ogg" else "m4a"

    /** A reusable read buffer sized for the largest expected packet (AAC
     *  frames are a few KB; MP3 at 320 kbps ~800 bytes; headroom is cheap). */
    private val READ_BUFFER: ByteBuffer = ByteBuffer.allocateDirect(256 * 1024)

    companion object {
        private const val TAG = "SegmentRemuxer"
    }

    /**
     * The resume-side gate (called by AudioPreprocessor before any remux):
     * segments need a cache workspace that can hold the remaining bytes
     * (container copy is roughly the source size of the remaining audio).
     * Failing the gate is a silent fallback to decode-and-discard.
     */
    fun workspaceUsable(context: Context, inputPath: String, resumeOffsetSamples: Long, totalOutputSamples: Long): File? {
        val dir = File(context.cacheDir, "session_segments")
        // Create before gating (review 2026-12-02): usableSpace on a path
        // that does not exist yet returns 0, which would fail the gate on
        // every first run and silently kill the segmented path forever.
        if (!dir.exists() && !dir.mkdirs()) return null
        val file = java.io.File(inputPath)
        val fraction = if (totalOutputSamples > 0) resumeOffsetSamples.toDouble() / totalOutputSamples else 0.0
        val remainingFraction = (1.0 - fraction).coerceIn(0.0, 1.0)
        val needed = (file.length().toDouble() * remainingFraction).toLong()
        return if (dir.usableSpace >= needed + 16L * 1024 * 1024) dir else null
    }
}
