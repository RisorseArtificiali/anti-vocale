package com.antivocale.app.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import com.antivocale.app.util.concatFloatArrays
import com.antivocale.app.util.formatFileSize
import com.antivocale.app.util.onFailureRethrowingCancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Handles audio preprocessing for Gemma multimodal models (via LiteRT-LM).
 *
 * Converts audio files into 16kHz mono WAV ByteArrays using Android's
 * built-in MediaCodec and MediaExtractor APIs.
 *
 * Note: FFmpegKit was retired in January 2025. This implementation uses
 * native Android APIs which are more reliable and don't require external dependencies.
 */
@Singleton
class AudioPreprocessor @Inject constructor() {

    /**
     * TASK-1105 (Daniel-OS01 c6f68716): does [samples] contain speech, per
     * the same VAD the preprocessing path runs (no second model)? The one
     * owner of the speech-presence question: the whole-file no-speech
     * verdict ([PreprocessingResult.vadFoundNoSpeech]) and the pipeline's
     * blank-decode probe both route through here. Conservative on failure:
     * a VAD that cannot run (native load or inference errors) answers
     * false, "may hold speech", so the honest-no-speech verdict is never
     * claimed on inconclusive evidence.
     */
    fun containsSpeech(
        context: Context,
        samples: FloatArray,
        threadCount: Int,
        onnxProvider: String,
    ): Boolean = try {
        VadProcessor.detectSpeech(context, samples, threadCount, onnxProvider)
            .mergedRanges.isNotEmpty()
    } catch (e: Exception) {
        Log.w(TAG, "VAD speech check failed", e)
        false
    } catch (e: Error) {
        // Native load/init failures (UnsatisfiedLinkError etc.) match the
        // backend guards' tolerance: inconclusive, never a crash.
        Log.w(TAG, "VAD unavailable for speech check", e)
        false
    }

    companion object {
        private const val TAG = "AudioPreprocessor"

        /** Ogg page header size: capture pattern through the lacing-table length byte. */
        internal const val OGG_PAGE_HEADER_SIZE = 27

        /** Offset of the lacing-table entry count inside an Ogg page header. */
        internal const val OGG_SEGMENT_COUNT_OFFSET = 26

        /** Offset of the 8-byte little-endian granule position inside an Ogg page header. */
        internal const val OGG_GRANULE_OFFSET = 6

        /** Opus granule positions always run at 48 kHz, fixed by RFC 7845. */
        internal const val OPUS_CLOCK_HZ = 48000

        /** Sanity bound for the granule read: durations past one day are
         *  garbage (capture-pattern false positive, corrupt page); no
         *  accepted duration lives near it (the streaming path is unbounded
         *  in principle but no real recording parses past a day, and the
         *  whole-file clamp tops out at four hours). */
        internal const val MAX_SANE_GRANULE_SECONDS = 86400.0

        /**
         * VAD segments are merged up to the model's per-segment limit minus a 2s
         * margin (GH #50). The limit follows the request-time cap verbatim, so
         * every model keeps the historical 28s window at its 30s cap (gigaam
         * joined them in TASK-448: its 180s experiment measured quality
         * degrading from ~60s and collapsing by ~90s per pass); on low RAM TranscriptionMemoryPolicy
         * tightens the cap and this window follows.
         */
        internal fun vadMergeLimitSeconds(maxChunkDurationSeconds: Int?): Int =
            ((maxChunkDurationSeconds ?: 30) - 2).coerceAtLeast(1)

        /**
         * Chunk-count estimate for the streaming header (progress subtext and
         * PERF summary): CEIL of duration/cap, floor 1. Since TASK-410's
         * silence-aware placement the emitted count can EXCEED the estimate
         * (cuts only move backward, so chunks shrink below the cap); the
         * suffix logic drops the total when the stream passes it, so the
         * estimate stays an estimate, never a contract. A floor under-counts
         * by one for every non-exact multiple (TASK-444).
         * TASK-1037: the implementation moved to [StreamResume] (pure,
         * JVM-testable, the resumed-variant's shared source); this delegate
         * keeps the original call sites' shape.
         */
        internal fun expectedChunkCount(totalDurationSeconds: Double, chunkDurationSeconds: Int): Int =
            StreamResume.expectedChunkCount(totalDurationSeconds, chunkDurationSeconds)

        /**
         * The "/N" total for interim progress, or "" when showing a total would
         * mislead: the estimate is unknown (0 sentinel) or already exceeded by
         * the decoded stream. The estimate derives from the container's
         * duration tag, which can under-report the real decoded length, so the
         * emitted count can pass it (metadata drift, TASK-449); the total is
         * then dropped for the rest of the transcription instead of rendering
         * "Chunk N+1/N".
         */
        internal fun chunkTotalSuffix(expectedChunkCount: Int, emittedChunkIndex: Int): String =
            if (expectedChunkCount > emittedChunkIndex) "/$expectedChunkCount" else ""

        /**
         * GH #18: the container extension of [path] for error messages,
         * sanitized before it can reach a localized string: lowercase
         * alphanumerics, 1..8 chars (the same guard the retired
         * SharedAudioHandler whitelist message used). "" when the path has no
         * clean extension, so callers fall back to naming the MIME alone.
         */
        internal fun formatToken(path: String): String {
            val ext = path.substringAfterLast('/', path)
                .substringAfterLast('.', "")
                .lowercase()
            return if (ext.length in 1..8 && ext.all { it.isLetterOrDigit() }) ext else ""
        }

        private const val TARGET_SAMPLE_RATE = 16000
        private const val TARGET_CHANNELS = 1
        // TASK-1126 (GH #206): a sanity bound against pathological inputs
        // only (a mis-shared archive), NOT a media limit. Real limits are
        // governed by AUDIO DURATION: the whole-file arm refuses
        // over-ceiling audio before decode (the streaming arm refuses no
        // duration, TASK-1122 increment 4), and MediaExtractor reads only
        // the audio track (64-bit offsets), so container bytes never reach
        // memory. 64GB clears any phone-recorded media (8K60 runs ~1GB per
        // minute; an hour is ~60GB) so no real recording hits it. The old
        // 2GB whole-file-era bound rejected a 4K clip at ~4 minutes purely
        // on video bitrate. Metadata-less containers cannot be duration-
        // gated before decode and keep their own byte ceiling below.
        internal const val MAX_FILE_SIZE_BYTES = 64L * 1024 * 1024 * 1024

        // The whole-file arm's only guard for containers that carry no
        // duration metadata (the MPEG-TS class): the pre-read fails open,
        // so bytes are the sole pre-decode proxy. Above this, decoding
        // would grow a resident FloatArray with no bound until the heap
        // dies; the post-decode backstop alone fires too late. 2GB is the
        // historical bound, now scoped to exactly this class.
        internal const val UNKNOWN_DURATION_MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024

        // TASK-1122 increment 4: the remuxed-segment honesty tolerance (see
        // validateSegmentDurationHonesty). Muxer timescale rounding and codec
        // priming both land well under 100ms; a whole second is generous for
        // format drift while every real lie reports wildly past it.
        private const val SEGMENT_DURATION_TOLERANCE_SECONDS = 1.0
        private const val TIMEOUT_US = 10000L

        /** Streaming decode channel capacity; see the Channel construction site. */
        private const val STREAM_CHANNEL_CAPACITY = 2
    }

    /**
     * Result of audio preprocessing containing one or more audio chunks.
     */
    data class PreprocessingResult(
        val chunks: List<FloatArray>,
        val sampleRate: Int,
        val totalDurationSeconds: Double,
        val chunkCount: Int,
        val isVadSegmented: Boolean = false,
        /**
         * GH #92: per-chunk [start,end) offsets in the ORIGINAL clip's
         * coordinates, milliseconds, aligned with [chunks] BY CONSTRUCTION
         * (index i is chunk i's span; VAD paths use merged-segment offsets,
         * window paths use the slice offsets the chunker already computed).
         * Empty when no timing exists. Consumers build positional cues from
         * this and never re-derive offsets from chunk indices.
         */
        val chunkRangesMs: List<Pair<Long, Long>> = emptyList(),
        /** TASK-851: per-chunk (bufferMs, originalMs) anchors at every
         * constituent VAD segment's start (empty = the chunk is one
         * unstripped span; a flat chunkStartMs shift is then exact).
         * SentenceCueBuilder maps token times through them to the
         * ORIGINAL timeline, closing the merged-chunk cue drift. */
        val chunkAnchorsMs: List<List<Pair<Long, Long>>> = emptyList(),
        /** True when VAD completed with no segments and kept the full audio as a fallback. */
        val vadFoundNoSpeech: Boolean = false,
    )

    /**
     * A single chunk emitted by the streaming preprocessor.
     */
    data class StreamChunk(
        val samples: FloatArray,
        val sampleRate: Int,
        val chunkIndex: Int,
        val isLast: Boolean
    )

    /**
     * Metadata emitted before the first stream chunk.
     */
    data class StreamHeader(
        val sampleRate: Int,
        val totalDurationSeconds: Double,
        /** 0 = unknown: the container carries no KEY_DURATION, so the count is
         * unknowable pre-decode; consumers render progress without a total
         * instead of inventing one (estimate drift, code review 2026-09-04 F6). */
        val expectedChunkCount: Int,
        /** TASK-1037 phase 1: the offset this decode started at, in the same
         * 16 kHz output-sample timeline (0 = a full decode). The count above
         * covers ONLY what this stint emits (the remaining audio), so a
         * resumed header never announces the whole file's count. */
        val startOffsetSamples: Long = 0,
    )

    /**
     * Sealed output of the streaming preprocessor.
     */
    sealed class StreamEvent {
        data class Header(val header: StreamHeader) : StreamEvent()
        data class Chunk(val chunk: StreamChunk) : StreamEvent()
    }

    /**
     * Sealed class for preprocessing errors
     */
    sealed class PreprocessingError(message: String) : Exception(message) {
        data object FileNotFound : PreprocessingError("Audio file not found")
        data object FileTooLarge : PreprocessingError("Audio file exceeds the sanity size bound")
        data object InvalidFormat : PreprocessingError("Unable to determine audio format")
        /**
         * TASK-1122 increment 4 (GH #190): the only duration refusal left
         * is the whole-file memory ceiling (the pre-read, the post-decode
         * backstop and the in-loop measured bound all speak it); the
         * streaming path refuses no duration, so no path label remains.
         */
        data class DurationTooLong(val ceilingSeconds: Long, val durationSeconds: Double) :
            PreprocessingError("Audio exceeds ${ceilingSeconds / 60} minute limit")
        data object DurationUnknown : PreprocessingError("Could not determine audio duration")
        data class ConversionFailed(val reason: String) : PreprocessingError("Conversion failed: $reason")
        data class ChunkFailed(val chunkIndex: Int, val reason: String) : PreprocessingError("Chunk $chunkIndex failed: $reason")
        data object NoAudioTrack : PreprocessingError("No audio track found in file")

        /**
         * GH #18: the container parsed and holds an audio track, but this
         * device has no decoder for the track's MIME (e.g. DTS in a shared
         * .ts, Vorbis variants without a codec). With the copy-side extension
         * whitelist gone, this is the "unsupported format" refusal, raised at
         * the same MediaCodec.createDecoderByType call both decode paths
         * already make. [format] is the sanitized container extension (""
         * when the path carries no clean token); [mime] is the track MIME
         * from MediaExtractor. Together they name the format and the reason
         * in the user-facing message.
         */
        data class NoDecoder(val format: String, val mime: String) :
            PreprocessingError("No decoder on this device for .$format audio ($mime)")
    }

    /**
     * Prepares audio file for MediaPipe inference.
     *
     * @param inputPath Path to the source audio file
     * @param cacheDir Cache directory for intermediate files
     * @param maxChunkDurationSeconds Maximum chunk duration in seconds, *        null means no chunking (process entire audio as single chunk)
     * @return PreprocessingResult containing WAV chunks
     */
    fun prepareAudioForMediaPipe(
        inputPath: String,
        cacheDir: File,
        maxChunkDurationSeconds: Int? = 30,
        context: Context? = null,
        enableVad: Boolean = false,
        vadNumThreads: Int = 1,
        vadProvider: String = "cpu",
        availableRamBytes: Long? = null,
        maxHeapBytes: Long? = null
    ): PreprocessingResult {
        Log.d(TAG, "Preparing audio: $inputPath")
        validateInputFile(inputPath)
        if (availableRamBytes == null || maxHeapBytes == null) {
            // Visible so a future caller omitting the readings cannot silently
            // reintroduce a flat 600s cap looking like a low-memory device.
            Log.w(TAG, "Duration ceiling without memory readings: failing open to the 600s floor")
        }
        val ceiling = AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM, availableRamBytes, maxHeapBytes)
        val probedDuration = validateDuration(inputPath, ceiling)
        if (probedDuration == null) {
            // TASK-1126 review: a metadata-less container at sanity-bound
            // size would decode unbounded into one resident FloatArray
            // before the post-decode backstop can fire (the OOM the old
            // 2GB gate used to catch). Bytes are the only pre-decode proxy
            // for this class.
            checkUnknownDurationSize(inputPath)
        }

        // Extract and resample audio
        val audioData = extractToMonoFloat(inputPath, ceiling)

        // Get duration
        val duration = audioData.samples.size.toDouble() / audioData.sampleRate

        // Post-decode backstop for metadata-less containers: the pre-read fails
        // open when KEY_DURATION is absent, so for those files this decoded
        // length is the only ceiling evidence (the PCM is already resident here,
        // but that matches the pre-1.12 behavior instead of capping nothing).
        AudioDurationPolicy.overrunSeconds(audioData.samples.size, audioData.sampleRate, ceiling)?.let { measured ->
            Log.e(TAG, "Audio too long (post-decode): ${measured}s > ${ceiling}s ceiling")
            throw PreprocessingError.DurationTooLong(ceiling, measured)
        }

        Log.d(TAG, "Audio duration: ${duration}s")

        // Apply VAD silence stripping if enabled
        var samplesToProcess: FloatArray
        // GH #92: original-clip offset of samplesToProcess[0]. Zero for the full
        // decoded audio; the VAD single-segment path strips to one speech span, so
        // its buffer starts at that span's offset instead.
        var originMs = 0L
        var vadFoundNoSpeech = false
        if (enableVad && context != null) {
            try {
                val floatSamples = audioData.samples
                val vadResult = VadProcessor.detectSpeech(context, floatSamples, vadNumThreads, vadProvider)
                // Local reference-copy so the raw VAD output can be dropped (cleared)
                // as soon as the merged output exists, freeing it while the caller
                // proceeds (TASK-340 Fix 3).
                val segments = vadResult.speechSegments.toMutableList()
                val rangesMs = vadResult.mergedRanges.map { (start, end) ->
                    (start.toLong() * 1000L / audioData.sampleRate) to
                        (end.toLong() * 1000L / audioData.sampleRate)
                }

                // Multiple segments: merge adjacent ones up to the model's per-segment
                // limit minus a small margin (WhisperX-style; historically 28s for
                // Whisper's 30s window). No overlap = no repetition. Boundaries are on
                // VAD silence gaps.
                if (segments.size > 1) {
                    // TASK-1326: the merge limit rides the ONE Long-domain cap
                    // rule (clampedCapSamples, the TASK-1321 clamp's shared
                    // home), so an absurd cap reads as effectively uncapped
                    // here too, instead of wrapping the Int product negative
                    // and crashing mergeVadSegmentGroups's split branch.
                    val maxMergeSamples =
                        clampedCapSamples(audioData.sampleRate, vadMergeLimitSeconds(maxChunkDurationSeconds)).toInt()

                    val grouping =
                        mergeVadSegmentGroups(
                            segments, maxMergeSamples,
                            rangesMs = rangesMs, sampleRate = audioData.sampleRate,
                        )
                    val mergedSegments = grouping.merged
                    val mergedRangesMs = grouping.rangesMs
                    segments.clear()

                    Log.i(TAG, "VAD progressive: ${vadResult.speechSegments.size} raw → ${mergedSegments.size} merged segments, " +
                            "${"%.1f".format(vadResult.originalDurationSeconds)}s → " +
                            "${"%.1f".format(vadResult.totalSpeechDurationSeconds)}s speech")
                    return PreprocessingResult(
                        chunks = mergedSegments,
                        sampleRate = audioData.sampleRate,
                        totalDurationSeconds = vadResult.totalSpeechDurationSeconds,
                        chunkCount = mergedSegments.size,
                        isVadSegmented = true,
                        chunkRangesMs = mergedRangesMs,
                        chunkAnchorsMs = grouping.anchorsMs,
                    )
                }

                // Single segment: merge and use existing chunk logic
                val merged = concatFloatArrays(segments)
                segments.clear()

                val strippedDuration = merged.size.toDouble() / audioData.sampleRate
                Log.i(TAG, "VAD stripped ${"%.1f".format(vadResult.originalDurationSeconds)}s → " +
                        "${"%.1f".format(strippedDuration)}s (${vadResult.segmentCount} segments)")

                samplesToProcess = merged
                // The stripped buffer starts at the (single) speech span's offset, so
                // window slices below stay in original-clip coordinates.
                originMs = rangesMs.firstOrNull()?.first ?: 0L
                vadFoundNoSpeech = rangesMs.isEmpty()
            } catch (e: Exception) {
                Log.e(TAG, "VAD processing failed, using full audio", e)
                samplesToProcess = audioData.samples
            }
        } else {
            samplesToProcess = audioData.samples
        }

        val processedDuration = samplesToProcess.size.toDouble() / audioData.sampleRate

        // Chunk if necessary
        if (maxChunkDurationSeconds == null || processedDuration <= maxChunkDurationSeconds) {
            return PreprocessingResult(
                chunks = listOf(samplesToProcess),
                sampleRate = audioData.sampleRate,
                totalDurationSeconds = processedDuration,
                chunkCount = 1,
                chunkRangesMs = listOf(
                    originMs to originMs + (processedDuration * 1000).toLong()
                ),
                vadFoundNoSpeech = vadFoundNoSpeech,
            )
        } else {
            // TASK-410 prototype A: place the fixed-window cuts on silence
            // near each cap boundary (all audio kept; fixed cut when no
            // silence sits within the placer's search window).
            val cuts = SilenceAwareCutPlacer.cutOffsets(samplesToProcess, audioData.sampleRate, maxChunkDurationSeconds)
            return chunkFloatAudio(samplesToProcess, audioData.sampleRate, processedDuration, maxChunkDurationSeconds, originMs, cuts)
                .copy(vadFoundNoSpeech = vadFoundNoSpeech)
        }
    }

    /**
     * Streaming variant: produces audio chunks via Flow as MediaCodec decodes them.
     *
     * Emits StreamEvent.Header first (with total duration/chunk count), then
     * StreamEvent.Chunk for each transcription-sized chunk as it becomes available.
     * This allows the consumer to start transcribing chunk N while chunk N+1
     * is still being decoded.
     *
     * Falls back to collecting all chunks synchronously for VAD-enabled requests.
     */
    fun prepareAudioStream(
        inputPath: String,
        maxChunkDurationSeconds: Int? = 30,
        context: Context? = null,
        enableVad: Boolean = false,
        vadNumThreads: Int = 1,
        vadProvider: String = "cpu",
        availableRamBytes: Long? = null,
        maxHeapBytes: Long? = null,
        /** TASK-1037 phase 1: resume the decode at this many 16 kHz OUTPUT
         * samples (the pipeline's canonical timeline). Baseline
         * decode-and-discard: exact by construction, no seek. Zero (the
         * default) is every caller today: unchanged behavior. */
        startOffsetSamples: Long = 0,
    ): Flow<StreamEvent> = flow {
        require(startOffsetSamples >= 0) { "startOffsetSamples must be >= 0" }
        validateInputFile(inputPath)

        // The whole-file delegation below validates with its own (tighter)
        // ceiling: pre-reading STREAMING here would duplicate the metadata
        // open for a request that actually decodes whole-file.
        // TASK-1122 increment 4 (GH #190): the streaming path enforces NO
        // duration ceiling at any length; the decode is chunked and
        // checkpointed, and the header below reads the duration it needs
        // itself, so there is no probe to keep here either.
        val decodeWholeFile = enableVad && context != null
        require(!(decodeWholeFile && startOffsetSamples > 0)) {
            "startOffsetSamples is the pipelined path's resume mechanism; the whole-file/VAD arm does not support it"
        }

        // VAD requires full audio — use synchronous path and emit results
        if (decodeWholeFile) {
            val result = prepareAudioForMediaPipe(
                inputPath = inputPath,
                cacheDir = File(File(inputPath).parent ?: "."),
                maxChunkDurationSeconds = maxChunkDurationSeconds,
                context = context,
                enableVad = true,
                vadNumThreads = vadNumThreads,
                vadProvider = vadProvider,
                availableRamBytes = availableRamBytes,
                maxHeapBytes = maxHeapBytes
            )
            emit(StreamEvent.Header(StreamHeader(
                sampleRate = result.sampleRate,
                totalDurationSeconds = result.totalDurationSeconds,
                expectedChunkCount = result.chunkCount
            )))
            result.chunks.forEachIndexed { i, chunk ->
                emit(StreamEvent.Chunk(StreamChunk(
                    samples = chunk,
                    sampleRate = result.sampleRate,
                    chunkIndex = i,
                    isLast = i == result.chunks.lastIndex
                )))
            }
            return@flow
        }

        // Streaming path: decode and emit chunks through the streaming
        // decode shared with the resumed wrapper: a private chunker, an
        // unbounded append budget and the tail flushed at EOS (the
        // fresh-run shape every consumer and test knows).
        // Fresh run: the defaults carry the fresh shape (no carry, no
        // budget, tail flushed).
        streamingDecodeFlow(
            inputPath = inputPath,
            maxChunkDurationSeconds = maxChunkDurationSeconds,
            startOffsetSamples = startOffsetSamples,
        ).collect { emit(it) }
    }

    /**
     * The streaming decode the pipelined path runs: ONE decoder thread over
     * the capacity-2 channel (the buffering profile TASK-416 pinned).
     *
     * Fresh runs pass [carry] = null: the call owns a private [StreamChunker]
     * and flushes its tail at EOS, exactly the pre-TASK-1041 shape. The
     * resumed wrapper (prepareSessionResumedStream) passes ONE chunker
     * shared by every segment, caps each segment's appended samples at its
     * packet-grid boundary ([appendBudgetSamples]) so the shared chunk grid
     * never sees past-boundary audio, and flushes the tail only on the
     * final segment ([flushTail]) so the accumulator carries across joins.
     */
    private fun streamingDecodeFlow(
        inputPath: String,
        maxChunkDurationSeconds: Int?,
        startOffsetSamples: Long,
        carry: StreamChunker? = null,
        appendBudgetSamples: Long = Long.MAX_VALUE,
        flushTail: Boolean = true,
    ): Flow<StreamEvent> = flow {
        require(startOffsetSamples >= 0) { "startOffsetSamples must be >= 0" }
        require(appendBudgetSamples >= 0) { "appendBudgetSamples must be >= 0" }
        // Capacity 2 (one chunk in flight, one pre-decoded) is all the
        // overlap the pipeline needs: inference is always the bottleneck,
        // and BUFFERED (64) would let the hardware decoder sprint ahead
        // and pin 64 chunks of PCM on the dalvik heap: 64 x 60s x
        // AudioDurationPolicy.PCM_BYTES_PER_SECOND = 240MiB at the largest
        // capped chunk in the catalog, Parakeet (code review 2026-09-04,
        // F1; anchor updated when gigaam's cap dropped to 30s).
        val channel = Channel<StreamEvent>(capacity = STREAM_CHANNEL_CAPACITY)
        val decoderThread = Thread {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(inputPath)
                val audioTrackIndex = findAudioTrack(extractor)
                val inputFormat = extractor.getTrackFormat(audioTrackIndex)
                extractor.selectTrack(audioTrackIndex)
                val inputSampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val inputChannels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!

                // getLong returns 0 when KEY_DURATION is absent, and the tag
                // itself can under-report Opus-in-Ogg (GH #91): the granule
                // read is the value validateDuration already trusts for the
                // same file, so the header must agree with it or the interim
                // count contradicts what was validated.
                val granuleSeconds = getOggGranuleDuration(inputPath)
                val durationUs = inputFormat.getLong(MediaFormat.KEY_DURATION)
                val totalDurationSeconds = when {
                    granuleSeconds > 0 -> granuleSeconds
                    else -> durationUs / 1_000_000.0
                }

                val expectedChunks = when {
                    maxChunkDurationSeconds == null -> 1
                    totalDurationSeconds <= 0 -> 0
                    else -> expectedChunkCount(totalDurationSeconds, maxChunkDurationSeconds)
                }

                val outputSampleRate = if (inputSampleRate != TARGET_SAMPLE_RATE) TARGET_SAMPLE_RATE else inputSampleRate

                // TASK-586: same rule as the whole-file path: the DECODER'S
                // output rate rules the per-chunk resampling; the declared
                // input rate is only the pre-decode assumption (the header's
                // duration estimate already comes from the granule/duration,
                // not from sample counts).
                var decodeRate = inputSampleRate

                // TASK-1037 phase 1: a resumed stint announces the count for
                // the REMAINING audio only; the offset rides the header so
                // the consumer can seed its global timeline.
                val headerChunks = if (startOffsetSamples > 0) {
                    StreamResume.expectedChunkCountFrom(
                        totalDurationSeconds, maxChunkDurationSeconds, startOffsetSamples, outputSampleRate)
                } else expectedChunks
                channel.trySendBlocking(StreamEvent.Header(StreamHeader(
                    sampleRate = outputSampleRate,
                    totalDurationSeconds = totalDurationSeconds,
                    expectedChunkCount = headerChunks,
                    startOffsetSamples = startOffsetSamples,
                )))

                val decoder = createDecoderOrThrow(mime, inputPath)
                // TASK-1041 carry: the chunker owning this decode's
                // accumulate/cut/emit state. Fresh runs own a private one
                // here; the resumed wrapper passes ONE chunker shared by
                // every segment so the not-yet-cut tail carries across
                // segment joins. outputSampleRate above resolves to
                // TARGET_SAMPLE_RATE on both of its own branches, so a
                // wrapper-created carry (built at TARGET_SAMPLE_RATE)
                // always agrees with it.
                val chunker = carry ?: StreamChunker(outputSampleRate, maxChunkDurationSeconds)
                var budgetRemaining = appendBudgetSamples
                var chunkIndex = 0
                // TASK-1037 phase 1: the running discard counters. skipRemaining
                // hits 0 exactly when the canonical timeline reaches the resume
                // point; from then on the loop is byte-identical to a full
                // decode started at that point.
                var skippedSamples = 0L
                var skipRemaining = startOffsetSamples
                // Whether THIS decode instance has already produced an
                // output buffer. The TASK-586 rate-correction guard below
                // must be decode-local, not carry-local: the carry holds
                // previous segments' content, and every remuxed segment's
                // decoder re-reports its real rate before its first buffer
                // (the opus-declares-16k case), so segment 1..N must honor
                // it exactly like segment 0 and a fresh run did.
                var sawOutputBuffer = false
                fun emitChunk(samples: FloatArray, isLast: Boolean) {
                    channel.trySendBlocking(StreamEvent.Chunk(StreamChunk(
                        samples = samples,
                        sampleRate = outputSampleRate,
                        chunkIndex = chunkIndex,
                        isLast = isLast
                    )))
                    chunkIndex++
                }
                try {
                    decoder.configure(inputFormat, null, null, 0)
                    decoder.start()

                    val bufferInfo = MediaCodec.BufferInfo()
                    var inputEOS = false
                    var outputEOS = false

                    while (!outputEOS) {
                        if (!inputEOS) {
                            val inputBufferIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                            if (inputBufferIndex >= 0) {
                                val inputBuffer = decoder.getInputBuffer(inputBufferIndex)
                                val sampleSize = extractor.readSampleData(inputBuffer!!, 0)
                                if (sampleSize < 0) {
                                    decoder.queueInputBuffer(inputBufferIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputEOS = true
                                } else {
                                    decoder.queueInputBuffer(inputBufferIndex, 0, sampleSize, extractor.sampleTime, 0)
                                    extractor.advance()
                                }
                            }
                        }

                        val outputBufferIndex = decoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                        if (outputBufferIndex >= 0) {
                            // Review 2026-12-02: lock the TASK-586 rate guard
                            // only on buffers carrying REAL samples - an OEM
                            // zero-size buffer before the format-changed event
                            // must not lock the wrong rate.
                            if (bufferInfo.size > 0) sawOutputBuffer = true
                            val outputBuffer = decoder.getOutputBuffer(outputBufferIndex)
                            if (outputBuffer != null && bufferInfo.size > 0) {
                                var decoded = decodeChunkToMonoFloat(outputBuffer, bufferInfo, inputChannels)
                                if (decodeRate != TARGET_SAMPLE_RATE) {
                                    decoded = resampleFloat(decoded, decodeRate.toDouble() / TARGET_SAMPLE_RATE)
                                }
                                // TASK-1037 phase 1: the decode-and-discard
                                // skip. Applied AFTER the resampler so the
                                // count is in the canonical 16 kHz timeline;
                                // the resampler's own warmup samples (the
                                // fractional tail it carries) differ slightly
                                // from a seek-based resume, which is exactly
                                // why discard is the exact baseline and seek
                                // only an optimization phase 0 measured.
                                if (skipRemaining > 0) {
                                    val keep = StreamResume.keepAfterSkip(
                                        alreadySkipped = skippedSamples,
                                        decodedCount = decoded.size,
                                        skipTarget = startOffsetSamples)
                                    skippedSamples += keep.keepFrom
                                    skipRemaining = startOffsetSamples - skippedSamples
                                    if (keep.keepFrom >= decoded.size) {
                                        decoder.releaseOutputBuffer(outputBufferIndex, false)
                                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEOS = true
                                        continue
                                    }
                                    decoded = decoded.copyOfRange(keep.keepFrom, decoded.size)
                                }
                                // TASK-1041 carry: apply the segment budget
                                // BEFORE appending so the shared chunker
                                // never sees past-boundary samples; the
                                // boundary sits on the packet grid, so the
                                // cap always lands on a whole decoder
                                // buffer (no split piece) and the carried
                                // cuts stay on the baseline's grid.
                                val piece = when {
                                    budgetRemaining == Long.MAX_VALUE -> decoded
                                    budgetRemaining <= 0L -> null
                                    decoded.size.toLong() > budgetRemaining ->
                                        decoded.copyOfRange(0, budgetRemaining.toInt())
                                    else -> decoded
                                }
                                if (piece != null && piece.isNotEmpty()) {
                                    if (budgetRemaining != Long.MAX_VALUE) {
                                        budgetRemaining -= piece.size
                                    }
                                    for (chunk in chunker.append(piece)) {
                                        emitChunk(chunk, isLast = false)
                                    }
                                }
                            }
                            decoder.releaseOutputBuffer(outputBufferIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEOS = true
                        } else if (outputBufferIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val changed = runCatching {
                                decoder.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            }.getOrNull()
                            if (changed != null && changed != decodeRate) {
                                if (!sawOutputBuffer) {
                                    Log.w(TAG, "Decoder output rate $changed != container rate $decodeRate; resampling from the real rate (TASK-586)")
                                    decodeRate = changed
                                } else {
                                    Log.e(TAG, "Decoder output rate changed to $changed after decoding started at $decodeRate; ignoring (unsupported mid-stream rate change)")
                                }
                            }
                            Log.d(TAG, "Output format changed: ${decoder.outputFormat}")
                        }
                    }
                } finally {
                    try { decoder.stop() } catch (_: Exception) {}
                    decoder.release()
                }

                // Emit remaining samples as final chunk(s). The index is the NEXT
                // sequential slot (not -1): the orchestrator renders 'Chunk i/N',
                // the chunk-nav notification keys on chunkIndex >= 0, and the
                // TTFT/PERF instrumentation keys on chunkIndex == 0, so a -1
                // here mislabels the last chunk, drops it from the nav, and
                // silences the instrumentation for single-chunk files
                // (code review 2026-09-04, F2).
                // TASK-1041 carry: only the FINAL segment flushes; an
                // interior segment's tail is carried accumulator content
                // that emits a moment later, once the next segment decodes
                // past it. The tail rules themselves (over-cap tails cut
                // on silence, TASK-410) live in StreamChunker.flushTail;
                // its LAST piece is this stream's final chunk.
                if (flushTail) {
                    val tail = chunker.flushTail()
                    for (i in tail.indices) {
                        emitChunk(tail[i], isLast = i == tail.lastIndex)
                    }
                }
                // TASK-1037 phase 1 (code review): EOS with the skip still
                // outstanding means the container's decoded length is SHORTER
                // than the offset (duration-tag drift, the TASK-449 class, or
                // a replaced source). Silently completing here would hand the
                // consumer a zero-chunk stint that reads as success, so the
                // refusal is loud and carries both numbers.
                if (skipRemaining > 0) {
                    throw PreprocessingError.ConversionFailed(
                        "resume offset $startOffsetSamples samples reached end of audio after $skippedSamples decoded samples")
                }

                channel.close()
            } catch (e: PreprocessingError) {
                channel.close(e)
            } catch (e: Exception) {
                Log.e(TAG, "Error streaming audio", e)
                channel.close(PreprocessingError.ConversionFailed(e.message ?: "Unknown error"))
            } finally {
                extractor.release()
            }
        }
        decoderThread.start()

        try {
            for (event in channel) {
                emit(event)
            }
        } catch (e: PreprocessingError) {
            throw e
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            // TASK-1037 phase 4 device proof: a downstream consumer throw
            // (the pause boundary's escape) or a job cancellation must
            // pass UNWRAPPED: this block's generic arm used to convert
            // both into ConversionFailed, which swallowed the pause
            // sentinel and misreported a real cancellation as a decode
            // failure. Producer-side decode errors arrive as the channel's
            // close cause and keep their PreprocessingError shape above.
            throw e
        } catch (e: Exception) {
            throw PreprocessingError.ConversionFailed(e.message ?: "Unknown error")
        } finally {
            decoderThread.interrupt()
        }
    }

    /**
     * TASK-1041: the resumed-stint entry point. Segments the remaining
     * input via packet-level remux (SegmentRemuxer, container copy, no
     * decode) and decodes each segment from its own zero through the same
     * streaming decode every fresh run uses, discarding its bounded
     * overlap head (~30s; the proven skip arithmetic whose parity proof is
     * SegmentedResume's, JVM-pinned). THE CHUNKER-ACCUMULATOR CARRY: ONE
     * [StreamChunker] is held across ALL segments, each segment's appended
     * samples stop at its packet-grid boundary, and only the final segment
     * flushes the tail, so cuts land on the SAME chunk grid the
     * uninterrupted baseline used instead of re-cutting at segment-local
     * silence (the 195-vs-186 chunk drift the first device leg measured).
     * The stream the consumer sees is exactly the shape the old
     * decode-and-discard resume produced: ONE header for the whole file
     * (the original total duration and the resume offset ride it, so the
     * orchestrator's global cursor seeding and chunk-0 logic are
     * untouched), then chunks renumbered continuously across segments.
     * Segments are invisible to the session store and the UI: per-chunk
     * session_chunks remain the checkpoint ledger, and the crash-loop
     * tombstone composes because it runs before this call and the plan is
     * built from the adjusted offset (AC #4/#5).
     *
     * When the format takes the fallback disposition
     * (SegmentedResume.remuxSupported, per-format table: wav by design -
     * pass-through decode costs IO seconds, not codec minutes; flac and
     * exotic mimes for want of a fixed frame grid; opus below API 29), or
     * the remux itself fails at runtime (OEM muxer quirks; MP3-in-MP4 is
     * version-dependent), this delegates to the exact old path - the
     * fallback IS the previous behavior, never an error.
     */
    fun prepareSessionResumedStream(
        inputPath: String,
        maxChunkDurationSeconds: Int? = 30,
        resumeOffsetSamples: Long,
        context: Context,
        availableRamBytes: Long? = null,
        maxHeapBytes: Long? = null,
    ): Flow<StreamEvent> = flow {
        require(resumeOffsetSamples >= 0) { "resumeOffsetSamples must be >= 0" }
        // A zero offset is every fresh pipelined run: the planner refuses it
        // and the delegation below is exactly the old path, unchanged.

        // Same duration precedence the streaming decoder's header uses
        // (granule over the container tag, the GH #91 rule), because the
        // planner's boundaries live on the output timeline that estimate
        // describes.
        val totalDurationSeconds = runCatching {
            getOggGranuleDuration(inputPath).takeIf { it > 0.0 }
                ?: getMediaExtractorDuration(inputPath)
        }.getOrDefault(0.0)
        val totalOutputSamples = (totalDurationSeconds * TARGET_SAMPLE_RATE).toLong()

        val segmented = runCatching {
            buildSegmentedResume(inputPath, resumeOffsetSamples, totalOutputSamples, context)
        }.onFailureRethrowingCancel {
            Log.w(TAG, "Segmented resume unavailable; falling back to decode-and-discard", it)
        }.getOrNull()

        if (segmented == null || segmented.segments.isEmpty()) {
            if (resumeOffsetSamples > 0) {
                Log.i(TAG, "TASK-1041: decode-and-discard resume from $resumeOffsetSamples samples " +
                    "(segmented path unavailable for this format or run)")
            }
            // A cancellation surfacing as remux-null must not spin up the
            // full decode-and-discard (review 2026-12-02).
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            prepareAudioStream(
                inputPath = inputPath,
                maxChunkDurationSeconds = maxChunkDurationSeconds,
                enableVad = false,
                availableRamBytes = availableRamBytes,
                maxHeapBytes = maxHeapBytes,
                startOffsetSamples = resumeOffsetSamples,
            ).collect { emit(it) }
            return@flow
        }

        val workspace = segmented.workspace
        // The decode-and-discard resume, verbatim: the fallback IS the
        // previous behavior.
        suspend fun fallbackToDiscard() = prepareAudioStream(
            inputPath = inputPath,
            maxChunkDurationSeconds = maxChunkDurationSeconds,
            enableVad = false,
            availableRamBytes = availableRamBytes,
            maxHeapBytes = maxHeapBytes,
            startOffsetSamples = resumeOffsetSamples,
        ).collect { emit(it) }

        // TASK-1041 carry: ONE chunker across ALL segments. Each segment
        // decodes from its own zero through the shared streaming decode,
        // discarding its bounded overlap head; its appended samples stop
        // at its packet-grid boundary (the budget below) and only the
        // final segment flushes the tail, so the accumulator carries
        // across the joins and cuts land on the SAME grid the
        // uninterrupted baseline used (the re-cut drift the first device
        // leg measured is closed at the source). outputSampleRate inside
        // the decode always resolves to TARGET_SAMPLE_RATE, which is what
        // the carry is built at.
        val carry = StreamChunker(TARGET_SAMPLE_RATE, maxChunkDurationSeconds)
        var chunkIndex = 0
        var headerEmitted = false
        var emitted = false
        try {
            val segments = segmented.segments
            for ((index, prepared) in segments.withIndex()) {
                val isFinalSegment = index == segments.lastIndex
                // The input checks prepareAudioStream runs for any input it
                // decodes (the pre-carry wrapper got them by calling it per
                // segment; these files are this run's own remuxes, so the
                // metadata open is the whole cost). The honesty probe rode
                // here in an earlier TASK-1122 increment-4 shape; it lives
                // at write time in buildSegmentedResume now.
                val segmentPath = prepared.file.absolutePath
                validateInputFile(segmentPath)
                // Interior budget (review 2026-12-02 + the carry): each
                // non-final segment's appended samples stop AT its
                // boundary (the planner holds it on the packet grid, so
                // the cap never splits a decoder buffer and the overrun
                // the +1 payload packet can add is simply never appended);
                // the final segment is bounded by the file end.
                val budget = if (isFinalSegment) Long.MAX_VALUE
                    else prepared.segment.endOutputSamples - prepared.segment.boundaryOutputSamples
                streamingDecodeFlow(
                    inputPath = segmentPath,
                    maxChunkDurationSeconds = maxChunkDurationSeconds,
                    startOffsetSamples = prepared.segment.discardOutputSamples,
                    carry = carry,
                    appendBudgetSamples = budget,
                    flushTail = isFinalSegment,
                ).collect { event ->
                    when (event) {
                        is StreamEvent.Header -> {
                            if (!headerEmitted) {
                                headerEmitted = true
                                // ONE header for the whole resume: the
                                // consumer must not see per-segment
                                // totals (they would overwrite the run's
                                // totalDurationSeconds). expectedChunkCount
                                // is computed from the continuous-span
                                // arithmetic and the carried grid keeps the
                                // delivered count on the continuous-span
                                // cuts; the estimate itself stays an
                                // estimate (the suffix logic drops a total
                                // the stream passes, TASK-449).
                                emit(StreamEvent.Header(StreamHeader(
                                    sampleRate = event.header.sampleRate,
                                    totalDurationSeconds = totalDurationSeconds,
                                    expectedChunkCount = StreamResume.expectedChunkCountFrom(
                                        totalDurationSeconds, maxChunkDurationSeconds,
                                        resumeOffsetSamples, event.header.sampleRate),
                                    startOffsetSamples = resumeOffsetSamples,
                                )))
                            }
                        }
                        is StreamEvent.Chunk -> {
                            // Interior segments never mark isLast (their
                            // tail flush is suppressed); the strip is a
                            // cheap guard on the wrapper's own contract.
                            emit(StreamEvent.Chunk(event.chunk.copy(
                                isLast = if (isFinalSegment) event.chunk.isLast else false,
                                chunkIndex = chunkIndex)))
                            chunkIndex++
                            emitted = true
                        }
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Per-segment decode failure (an OEM muxer/decoder quirk the
            // container copy exposed): degrade to the old path ONLY when
            // nothing was emitted yet - a mid-stream restart cannot un-emit
            // chunks the consumer already processed, so after the first
            // emission the run fails the same way a failed whole-file decode
            // always has.
            if (emitted) throw e
            runCatching { workspace.deleteRecursively() }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            Log.w(TAG, "Segment decode failed before emission; falling back to decode-and-discard", e)
            fallbackToDiscard()
            return@flow
        } finally {
            runCatching { workspace.deleteRecursively() }
                .onFailure { Log.w(TAG, "Segment workspace cleanup failed for $workspace", it) }
        }
    }

    private data class PreparedSegment(val segment: SegmentedResume.Segment, val file: File)
    private data class PreparedSegments(val segments: List<PreparedSegment>, val workspace: File)

    /**
     * Probes the file, plans the boundaries, remuxes the packets. Any
     * failure (unsupported format, plan refusal, remux error, no workspace
     * space) returns null and the caller falls back. A single-segment plan
     * that starts at packet zero is the old path with a copy step for no
     * time saved, so it also returns null - the discard IS the old skip.
     */
    private suspend fun buildSegmentedResume(
        inputPath: String,
        resumeOffsetSamples: Long,
        totalOutputSamples: Long,
        context: Context,
    ): PreparedSegments? {
        if (totalOutputSamples <= 0L) return null
        val remuxer = SegmentRemuxer()
        val track = remuxer.probe(inputPath) ?: return null
        val plan = SegmentedResume.plan(
            frameSamples = track.frameSamples,
            inputSampleRate = track.sampleRate,
            totalOutputSamples = totalOutputSamples,
            resumeOffsetSamples = resumeOffsetSamples,
        ) ?: return null
        if (plan.segments.size == 1 && plan.segments[0].decodeStartFrame == 0L) return null
        // Container copy needs roughly the remaining bytes of source in
        // cache; failing the gate is a silent fallback, not an error.
        val workspaceRoot = remuxer.workspaceUsable(
            context, inputPath, resumeOffsetSamples, totalOutputSamples) ?: return null
        val workspace = File(workspaceRoot, "run_${System.currentTimeMillis()}")
        // One session decodes at a time (the single activeSessionTaskId);
        // leftovers here are only a killed process's un-cleaned run dirs.
        workspaceRoot.listFiles()?.forEach { it.deleteRecursively() }
        if (!workspace.mkdirs()) return null

        val outerContext = kotlinx.coroutines.currentCoroutineContext()
        val cancelled = { !outerContext.isActive }
        val remuxed = remuxer.remux(inputPath, plan, track, workspace, cancelled) ?: run {
            workspace.deleteRecursively()
            return null
        }
        // TASK-1122 increment 4: the honesty probe at WRITE time. A
        // dishonest remux (metadata claiming more than its source) loses
        // ONLY the segmented resume here, silently, the same contract every
        // creator-side gate keeps; the same lie in the decode loop after
        // the first emission would hard-fail a run decode-and-discard can
        // still complete.
        val sourceSeconds = totalOutputSamples.toDouble() / track.sampleRate
        if (remuxed.segments.any { !segmentDurationHonest(it.absolutePath, sourceSeconds) }) {
            workspace.deleteRecursively()
            return null
        }
        return PreparedSegments(
            segments = plan.segments.zip(remuxed.segments).map { (segment, file) ->
                PreparedSegment(segment, file)
            },
            workspace = workspace,
        )
    }

    private data class MonoAudioData(
        val samples: FloatArray,
        val sampleRate: Int
    )

    /**
     * Extracts audio from file and converts to mono FloatArray in a single pass.
     *
     * Reads directly from MediaCodec's output ByteBuffer, performs stereo→mono
     * averaging and normalizes to float [-1.0, 1.0] without intermediate ByteArrays.
     * Resamples to 16kHz when input differs — avoids forcing backends to
     * process ratio× more data than necessary.
     */
    private fun extractToMonoFloat(inputPath: String, decodeCeilingSeconds: Long): MonoAudioData {
        val extractor = MediaExtractor()

        try {
            extractor.setDataSource(inputPath)

            val audioTrackIndex = findAudioTrack(extractor)
            val inputFormat = extractor.getTrackFormat(audioTrackIndex)
            extractor.selectTrack(audioTrackIndex)

            val inputSampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val inputChannels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!

            Log.d(TAG, "Input: $mime, ${inputSampleRate}Hz, $inputChannels channels")

            val decoder = createDecoderOrThrow(mime, inputPath)
            // TASK-416: resample per decode chunk through the streaming resampler so
            // the input-rate signal is never held whole (the old collect-then-merge
            // held chunks + merged copy, ~230MB for a 10-minute 48kHz file: the
            // Crashlytics Java-heap OOM class). sampleChunks collect 16kHz output.
            // TASK-586: the resampler keys on the DECODER'S OUTPUT rate, not the
            // container's declared input rate: opus decoders always output 48k
            // even when the track format declares 16k, and consuming 48k PCM as
            // 16k tripled the duration (the 90s -> 270s report). The output rate
            // arrives at INFO_OUTPUT_FORMAT_CHANGED, which by contract precedes
            // the first output buffer; if it never arrives, the declared rate
            // stands.
            var decodeRate = inputSampleRate
            var streamResampler: SincStreamResampler? =
                if (decodeRate != TARGET_SAMPLE_RATE)
                    SincStreamResampler(decodeRate.toDouble() / TARGET_SAMPLE_RATE) else null
            val sampleChunks = mutableListOf<FloatArray>()
            var decodedSamples = 0
            try {
                decoder.configure(inputFormat, null, null, 0)
                decoder.start()

                val bufferInfo = MediaCodec.BufferInfo()
                var inputEOS = false
                var outputEOS = false

                while (!outputEOS) {
                    if (!inputEOS) {
                        val inputBufferIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                        if (inputBufferIndex >= 0) {
                            val inputBuffer = decoder.getInputBuffer(inputBufferIndex)
                            val sampleSize = extractor.readSampleData(inputBuffer!!, 0)

                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(
                                    inputBufferIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputEOS = true
                            } else {
                                decoder.queueInputBuffer(
                                    inputBufferIndex, 0, sampleSize,
                                    extractor.sampleTime, 0
                                )
                                extractor.advance()
                            }
                        }
                    }

                    val outputBufferIndex = decoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                    if (outputBufferIndex >= 0) {
                        val outputBuffer = decoder.getOutputBuffer(outputBufferIndex)

                        if (outputBuffer != null && bufferInfo.size > 0) {
                            val chunk = decodeChunkToMonoFloat(outputBuffer, bufferInfo, inputChannels)
                            val targetRateChunk = streamResampler?.process(chunk) ?: chunk
                            if (targetRateChunk.isNotEmpty()) {
                                sampleChunks.add(targetRateChunk)
                                // Fable adversarial review (GH #91 precedent): a
                                // container whose DECLARED duration under-reports
                                // the stream passes both pre-decode gates on the
                                // lie; this in-loop bound measures the ACTUAL
                                // decoded seconds and refuses at the ceiling,
                                // while the PCM is still only the ceiling's worth
                                // (the budget the ceiling was derived from).
                                decodedSamples += targetRateChunk.size
                                AudioDurationPolicy.overrunSeconds(decodedSamples, TARGET_SAMPLE_RATE, decodeCeilingSeconds)?.let { measuredSeconds ->
                                    Log.e(TAG, "Audio too long (in-decode, declared metadata lied): " +
                                        "$measuredSeconds decoded > $decodeCeilingSeconds ceiling")
                                    throw PreprocessingError.DurationTooLong(decodeCeilingSeconds, measuredSeconds)
                                }
                            }
                        }

                        decoder.releaseOutputBuffer(outputBufferIndex, false)

                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputEOS = true
                        }
                    } else if (outputBufferIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // TASK-586: the decoder's OWN output rate is the truth.
                        val changed = runCatching {
                            decoder.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }.getOrNull()
                        if (changed != null && changed != decodeRate) {
                            if (sampleChunks.isEmpty()) {
                                Log.w(TAG, "Decoder output rate $changed != container rate $decodeRate; resampling from the real rate (TASK-586)")
                                decodeRate = changed
                                streamResampler = if (decodeRate != TARGET_SAMPLE_RATE)
                                    SincStreamResampler(decodeRate.toDouble() / TARGET_SAMPLE_RATE) else null
                            } else {
                                Log.e(TAG, "Decoder output rate changed to $changed after decoding started at $decodeRate; ignoring (unsupported mid-stream rate change)")
                            }
                        }
                        Log.d(TAG, "Output format changed: ${decoder.outputFormat}")
                    }
                }
            } finally {
                try { decoder.stop() } catch (_: Exception) {}
                decoder.release()
            }

            // Flush the resampler tail (outputs whose window crossed EOS), then merge.
            val tailChunk = streamResampler?.flush()
            if (tailChunk != null && tailChunk.isNotEmpty()) sampleChunks.add(tailChunk)
            // Chunks arrive at TARGET rate (streaming resample above): the merge is
            // a plain concatenation (mergeAndResample's target-rate branch); its
            // peak is 2x the FINAL size, not 2x the input-rate signal (TASK-416;
            // the collect-then-merge double-buffer of TASK-340 Fix 1a is superseded).
            val (finalSamples, finalRate) = mergeAndResample(sampleChunks, TARGET_SAMPLE_RATE)
            sampleChunks.clear()

            Log.d(TAG, "Extracted ${finalSamples.size} mono float samples at ${finalRate}Hz")
            return MonoAudioData(samples = finalSamples, sampleRate = finalRate)

        } catch (e: PreprocessingError) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error extracting audio", e)
            throw PreprocessingError.ConversionFailed(e.message ?: "Unknown error")
        } finally {
            extractor.release()
        }
    }

    /**
     * Merges the decoded input-rate chunks and resamples to 16kHz. The chunk
     * list is cleared before returning and the merged input-rate buffer
     * reference is dropped in the resample branch, so both are collectable
     * while the caller proceeds to chunk processing (TASK-340 Fix 1a).
     *
     * Since TASK-416 the production caller feeds already-resampled 16kHz chunks, so the
     * resampling branch below is exercised only by its pinning tests.
     */
    internal fun mergeAndResample(chunks: MutableList<FloatArray>, inputSampleRate: Int): Pair<FloatArray, Int> {
        var merged = concatFloatArrays(chunks)
        chunks.clear()

        return if (inputSampleRate != TARGET_SAMPLE_RATE) {
            val resampled = resampleFloat(merged, inputSampleRate.toDouble() / TARGET_SAMPLE_RATE)
            Log.d(TAG, "Resampled ${merged.size} samples ${inputSampleRate}Hz → ${resampled.size} samples ${TARGET_SAMPLE_RATE}Hz")
            merged = FloatArray(0)
            Pair(resampled, TARGET_SAMPLE_RATE)
        } else {
            Pair(merged, inputSampleRate)
        }
    }

    /**
     * Merges adjacent VAD segments up to [maxMergeSamples] per output group
     * (WhisperX-style: no overlap, boundaries on VAD silence gaps).
     *
     * Two-pass per group (sizes, then copy) so each output is a single
     * allocation instead of an O(N²) chain of intermediate arrays
     * (TASK-340 Fix 3).
     */
    /**
     * Groups adjacent VAD segments up to the per-chunk sample limit. When
     * [rangesMs] holds each input segment's original-clip offsets in ms
     * (GH #92), the returned ranges follow the SAME grouping so output chunk
     * i's cue is output range i: a group of segments spans first-start to
     * last-end, and a split of one long segment slices that segment's range
     * proportionally. Empty [rangesMs] yields empty grouped ranges. Callers
     * without ranges omit [rangesMs] and [sampleRate] (the sample rate only
     * converts split offsets, so it is never used without ranges).
     */
    internal fun mergeVadSegmentGroups(
        segments: List<FloatArray>,
        maxMergeSamples: Int,
        rangesMs: List<Pair<Long, Long>> = emptyList(),
        sampleRate: Int = 1,
    ): VadGrouping {
        val merged = mutableListOf<FloatArray>()
        val rs = rangesMs
        val mergedRanges = mutableListOf<Pair<Long, Long>>()
        val mergedAnchors = mutableListOf<List<Pair<Long, Long>>>()
        var start = 0
        while (start < segments.size) {
            // Pass 1: find the extent of this group and its total size.
            var groupSize = segments[start].size
            var end = start
            while (end + 1 < segments.size && groupSize + segments[end + 1].size <= maxMergeSamples) {
                end++
                groupSize += segments[end].size
            }

            // Pass 2: one allocation, copy each segment in.
            if (end == start && segments[start].size > maxMergeSamples) {
                // A single raw VAD segment longer than the merge limit (unbroken
                // speech): split it at the limit so it cannot bypass the model's
                // per-segment cap (GH #50 review finding).
                val seg = segments[start]
                val segRange = rs.getOrNull(start)
                var offset = 0
                while (offset < seg.size) {
                    val len = minOf(maxMergeSamples, seg.size - offset)
                    merged.add(seg.copyOfRange(offset, offset + len))
                    // A split piece is one unstripped span: no anchors.
                    mergedAnchors.add(emptyList())
                    if (segRange != null) {
                        val pieceStartMs = segRange.first + offset.toLong() * 1000L / sampleRate
                        val pieceEndMs = pieceStartMs + len.toLong() * 1000L / sampleRate
                        mergedRanges.add(pieceStartMs to pieceEndMs)
                    }
                    offset += len
                }
            } else if (end == start) {
                merged.add(segments[start])
                // One segment: one unstripped span, flat shift exact.
                mergedAnchors.add(emptyList())
                val segRange = rs.getOrNull(start)
                if (segRange != null) mergedRanges.add(segRange)
            } else {
                val combined = concatFloatArrays(segments.subList(start, end + 1))
                merged.add(combined)
                // Range-free callers pass an empty list: the ranges pair with
                // the input segments, so index them only when provided.
                if (rs.isNotEmpty()) {
                    mergedRanges.add(rs[start].first to rs[end].second)
                    // TASK-851: the concatenation STRIPPED the silence between
                    // this group's segments, so buffer times compress at every
                    // boundary; anchor each constituent segment's start so cue
                    // building can restore the original timeline.
                    val anchors = mutableListOf<Pair<Long, Long>>()
                    var bufferSamples = 0L
                    for (j in start..end) {
                        val bufferMs = bufferSamples * 1000L / sampleRate
                        anchors.add(bufferMs to rs[j].first)
                        bufferSamples += segments[j].size
                    }
                    mergedAnchors.add(anchors)
                } else {
                    // Range-free caller: nothing to anchor (and no ranges
                    // either; the flat fallback applies downstream).
                    mergedAnchors.add(emptyList())
                }
            }
            start = end + 1
        }
        return VadGrouping(merged, mergedRanges, mergedAnchors)
    }

    /** One merged chunk's grouping outputs (TASK-851 adds the anchors). */
    data class VadGrouping(
        val merged: List<FloatArray>,
        val rangesMs: List<Pair<Long, Long>>,
        /** Per-chunk (bufferMs, originalMs) anchors; EMPTY per chunk that is
         *  one unstripped span (flat shift exact there). */
        val anchorsMs: List<List<Pair<Long, Long>>>,
    )

    // Internal for the TASK-1126 sparse-file tests (same module).
    internal fun validateInputFile(inputPath: String) {
        val inputFile = File(inputPath)
        if (!inputFile.exists()) throw PreprocessingError.FileNotFound
        val fileSize = inputFile.length()
        if (fileSize > MAX_FILE_SIZE_BYTES) {
            // The rejection is user-visible but size-blind; this line makes
            // the mechanism self-diagnosing in a bug-report logcat (GH #206:
            // "long video fails" is duration-correlated only through the
            // video bitrate, and the observed size settles it in one read).
            Log.w(TAG, "rejecting ${formatToken(inputPath)} input: ${formatFileSize(fileSize)} " +
                "exceeds the ${formatFileSize(MAX_FILE_SIZE_BYTES)} container bound")
            throw PreprocessingError.FileTooLarge
        }
        if (fileSize == 0L) throw PreprocessingError.InvalidFormat
    }

    /**
     * Metadata pre-read enforcement (spec: the old post-decode check could not
     * enforce a heap-derived ceiling, because the full PCM was already resident
     * when it fired). Reads container duration only, no decode. Missing metadata
     * fails OPEN here; the whole-file path backstops those files post-decode.
     * The caller supplies the already-computed [ceilingSeconds] so one request
     * cannot enforce two different ceilings for the same path.
     */
    /**
     * Returns the probed duration in seconds, or null when the container
     * carries none (the whole-file caller must then bound the input by
     * bytes: the post-decode backstop alone would let a multi-GB
     * metadata-less capture decode unbounded into heap first).
     *
     * TASK-1122 increment 4 (GH #190): whole-file only. The streaming path
     * refuses no duration; its resumed-segment sibling check is the honesty
     * probe below. Internal for the JVM duration tests (real Ogg granule
     * bytes; MediaExtractor is JVM-stubbed).
     */
    internal fun validateDuration(
        inputPath: String,
        ceilingSeconds: Long,
    ): Double? {
        val duration = getAudioDuration(inputPath)
        if (duration <= 0.0) return null
        if (duration > ceilingSeconds) {
            Log.e(TAG, "Audio too long: ${duration}s > ${ceilingSeconds}s whole-file ceiling")
            throw PreprocessingError.DurationTooLong(ceilingSeconds, duration)
        }
        return duration
    }

    /**
     * TASK-1122 increment 4 (GH #190): the streaming path enforces no
     * absolute duration ceiling, so a remuxed resume segment is checked
     * only for HONESTY. The remux is a container copy of a packet range
     * of the source (timestamps preserved), so a segment probing longer
     * than the SOURCE's probed duration wrote garbage metadata; decoding
     * it would trust the same class of lie the old absolute bound caught.
     * The 1s tolerance covers muxer timescale rounding and codec priming
     * (both sub-100ms in practice) without admitting a real lie. Probed at
     * WRITE time in [buildSegmentedResume]: a dishonest segment loses ONLY
     * the segmented resume (the creator's silent null-return fallback,
     * before anything was emitted); the same lie surfacing in the decode
     * loop would hard-fail a run that decode-and-discard can still
     * complete. False only on the lie; a metadata-less segment is honest
     * (nothing to compare; the decode itself is packet-bounded).
     */
    internal fun segmentDurationHonest(
        segmentPath: String,
        sourceDurationSeconds: Double,
    ): Boolean {
        val duration = getAudioDuration(segmentPath)
        if (duration <= 0.0) return true
        if (duration > sourceDurationSeconds + SEGMENT_DURATION_TOLERANCE_SECONDS) {
            Log.e(TAG, "Remuxed segment lied: ${duration}s > source ${sourceDurationSeconds}s " +
                "(+${SEGMENT_DURATION_TOLERANCE_SECONDS}s tolerance) at $segmentPath")
            return false
        }
        return true
    }

    // Internal for the TASK-1126 sparse-file tests (same module).
    internal fun checkUnknownDurationSize(inputPath: String) {
        val fileSize = File(inputPath).length()
        if (fileSize > UNKNOWN_DURATION_MAX_FILE_BYTES) {
            Log.w(TAG, "rejecting ${formatToken(inputPath)} input with no duration metadata: " +
                "${formatFileSize(fileSize)} exceeds the " +
                "${formatFileSize(UNKNOWN_DURATION_MAX_FILE_BYTES)} metadata-less container bound " +
                "(bytes are the only pre-decode proxy for this class)")
            throw PreprocessingError.FileTooLarge
        }
    }

    private fun findAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
            if (mime?.startsWith("audio/") == true) return i
        }
        throw PreprocessingError.NoAudioTrack
    }

    /**
     * GH #18: decoder creation is the device-support decision point now that
     * the copy path accepts every file. createDecoderByType fails exactly
     * when no codec exists for the track MIME, so both decode paths and the
     * share-time probe route through this helper and raise the same typed
     * [PreprocessingError.NoDecoder] instead of a generic ConversionFailed.
     */
    private fun createDecoderOrThrow(mime: String, inputPath: String): MediaCodec =
        try {
            MediaCodec.createDecoderByType(mime)
        } catch (e: Exception) {
            Log.e(TAG, "No decoder on this device for $mime ($inputPath)", e)
            throw PreprocessingError.NoDecoder(formatToken(inputPath), mime)
        }

    /**
     * GH #18 share-time support probe. The copy path no longer rejects any
     * format, so the decoder is the arbiter; this parses the container header
     * and asks the same decoder-creation question the decode paths ask,
     * WITHOUT decoding PCM, so the share flow can fail fast with a typed,
     * localized error naming the format and the reason, instead of starting a
     * transcription that dies in the service seconds later.
     *
     * Returns null when the file is decodable; otherwise the container,
     * track, or decoder failure as a [PreprocessingError] (a subset of what
     * full preprocessing validates: duration and size ceilings stay the
     * service's authority). Runs in milliseconds; safe on Dispatchers.IO.
     */
    fun probeDecodable(inputPath: String): PreprocessingError? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(inputPath)
            val audioTrackIndex = findAudioTrack(extractor)
            val mime = extractor.getTrackFormat(audioTrackIndex).getString(MediaFormat.KEY_MIME)!!
            createDecoderOrThrow(mime, inputPath).release()
            null
        } catch (e: PreprocessingError) {
            e
        } catch (e: Exception) {
            // A non-media file (PDF, zip, text) fails at setDataSource;
            // the localized InvalidFormat beats raw framework noise.
            PreprocessingError.InvalidFormat} finally {
            extractor.release()
        }
    }

    /**
     * Converts a MediaCodec output chunk directly to mono FloatArray.
     *
     * Reads 16-bit PCM from the ByteBuffer, performs stereo→mono averaging,
     * and normalizes to [-1.0, 1.0] in a single pass — no intermediate ByteArrays.
     */
    private fun decodeChunkToMonoFloat(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        channels: Int
    ): FloatArray {
        val bytesPerFrame = channels * 2 // 16-bit = 2 bytes per channel
        val numFrames = info.size / bytesPerFrame
        val samples = FloatArray(numFrames)

        buffer.position(info.offset)
        buffer.order(ByteOrder.LITTLE_ENDIAN)

        for (i in 0 until numFrames) {
            samples[i] = if (channels == 2) {
                val left = buffer.short
                val right = buffer.short
                ((left.toInt() + right.toInt()) / 2) / 32768.0f
            } else {
                buffer.short / 32768.0f
            }
        }

        return samples
    }

    /**
     * Resamples a FloatArray using Kaiser-windowed sinc interpolation.
     * [ratio] = inputRate / targetRate (e.g. 48000/16000 = 3.0).
     *
     * Uses a 16-tap windowed-sinc filter with Kaiser window (beta=5.0) for ~50dB
     * stopband attenuation, suppressing aliasing artifacts that linear interpolation
     * leaves in the 4-8kHz band where ASR models are most sensitive.
     *
     * Coefficients are precomputed into a polyphase table so the inner loop is pure
     * multiply-accumulate with no transcendental function calls. The table comes from
     * [SincResamplerTable], the single definition shared with the streaming resampler.
     *
     * Performance-critical: without pre-resampling, high-rate input (e.g. 48kHz OGG)
     * passes ratio× more samples to sherpa-onnx — on-device benchmarking showed ~2x
     * Parakeet slowdown when this was accidentally removed.
     */
    private fun resampleFloat(input: FloatArray, ratio: Double): FloatArray {
        val outputSize = (input.size / ratio).toInt()
        if (outputSize == 0) return FloatArray(0)
        val output = FloatArray(outputSize)

        val numTaps = SincResamplerTable.NUM_TAPS
        val halfTaps = numTaps / 2
        val table = SincResamplerTable.build(ratio)

        // Inner loop: table lookup + multiply-accumulate only. TASK-723:
        // interpolated phase lookup, identical arithmetic to the streaming
        // twin's emit() (the bit-exact equivalence contract pins the two).
        for (i in 0 until outputSize) {
            val srcPos = i * ratio
            val center = srcPos.toInt()
            val frac = srcPos - center
            val phaseF = frac * SincResamplerTable.PHASES
            val p = phaseF.toInt().coerceIn(0, SincResamplerTable.PHASES - 1)
            val w = phaseF - p
            val c0 = p * numTaps
            val c1 = c0 + numTaps

            var sum = 0.0
            for (k in 0 until numTaps) {
                val idx = center + k - halfTaps
                if (idx >= 0 && idx < input.size) {
                    sum += input[idx] * (table[c0 + k] * (1.0 - w) + table[c1 + k] * w)
                }
            }
            output[i] = sum.toFloat()
        }

        return output
    }

    /**
     * Modified Bessel function I₀(x). Delegates to the single definition in
     * [SincResamplerTable]; kept as a method because SincResamplerTest accesses
     * it by name via reflection.
     */
    private fun besselI0(x: Double): Double = SincResamplerTable.besselI0(x)

    /**
     * Chunks float audio data into segments of specified duration.
     * [originMs] is the original-clip offset of `samples[0]` (nonzero when the
     * buffer is a stripped single VAD span); slice offsets are computed here, in
     * the slicing loop that already knows them, so the emitted chunk ranges are
     * exact including the shorter final window (GH #92). A non-positive
     * [maxChunkDurationSeconds] reads as no cap ([positiveCapSeconds],
     * TASK-1332): one whole-array chunk, the cuts array ignored exactly
     * as the streaming chunker ignores its placer under a null cap.
     */
    internal fun chunkFloatAudio(
        samples: FloatArray,
        sampleRate: Int,
        duration: Double,
        maxChunkDurationSeconds: Int,
        originMs: Long = 0L,
        cutOffsets: LongArray,
    ): PreprocessingResult {
        val chunks = mutableListOf<FloatArray>()
        val rangesMs = mutableListOf<Pair<Long, Long>>()
        // TASK-1332: a non-positive cap bounds nothing, so the shared rule
        // reads it as NO cap: one whole-array chunk, the caller's cuts
        // ignored exactly as the streaming chunker ignores its placer
        // under a null cap. Raw (the TASK-1326 clamp already zeroed the
        // span) a present cut failed the coercion on the empty range
        // (offset + 1, offset) and an exhausted cuts array spun empty
        // chunks forever; direct-call-only, every shipped producer guards
        // cap > 0 and the production pairing hands the placer the same
        // cap first.
        val cap = positiveCapSeconds(maxChunkDurationSeconds)
        // TASK-1326: the cap span rides the ONE Long-domain cap rule, so an
        // absurd cap degenerates the boundary to the array end (one whole
        // chunk) instead of wrapping hardMax negative; loop-invariant.
        val capSpan = if (cap != null) clampedCapSamples(sampleRate, cap) else null
        var offset = 0
        var chunkIndex = 0
        var nextCut = 0

        while (offset < samples.size) {
            // The boundary is the next silence-placed cut, or the cap when
            // none remains (the final chunk runs to the array end). The cut
            // is CLAMPED monotonic-in-(offset, offset+cap]: a malformed cuts
            // array must degrade to a fixed cut, never crash the decode.
            val hardMax = if (capSpan == null) samples.size
                else (offset + minOf(capSpan, (samples.size - offset).toLong())).toInt()
            val end = if (capSpan != null && nextCut < cutOffsets.size)
                cutOffsets[nextCut].toInt().coerceIn(offset + 1, hardMax)
                else hardMax
            chunks.add(samples.copyOfRange(offset, end))
            rangesMs.add(
                (originMs + offset.toLong() * 1000L / sampleRate) to
                    (originMs + end.toLong() * 1000L / sampleRate)
            )

            Log.d(TAG, "Created chunk $chunkIndex: ${end - offset} samples (cut at ${end / sampleRate}s)")

            offset = end
            nextCut++
            chunkIndex++
        }

        return PreprocessingResult(
            chunks = chunks,
            sampleRate = sampleRate,
            totalDurationSeconds = duration,
            chunkCount = chunks.size,
            chunkRangesMs = rangesMs
        )
    }

    /**
     * Gets audio duration. For Ogg Opus files, the last page's granule
     * position is the definitive source: Telegram voice messages can carry a
     * wrong or partial KEY_DURATION in the track format, and the same number
     * feeds the long-audio safeguards (GH #91). Falls back to MediaExtractor
     * for non-Opus files or unreadable granules.
     */
    fun getAudioDuration(inputPath: String): Double {
        val oggDuration = getOggGranuleDuration(inputPath)
        if (oggDuration > 0) return oggDuration
        return getMediaExtractorDuration(inputPath)
    }

    /**
     * Reads the last Ogg page's granule position and converts to seconds at
     * the Opus sample rate (48 kHz, fixed by the spec), minus the OpusHead
     * pre-skip per RFC 7845 4.2. Returns 0 for non-Opus files or any parse
     * failure (caller falls back to MediaExtractor).
     */
    internal fun getOggGranuleDuration(inputPath: String): Double {
        return try {
            val file = File(inputPath)
            if (!file.isFile || file.length() < OGG_PAGE_HEADER_SIZE) return 0.0
            RandomAccessFile(file, "r").use { raf ->
                // Opus gate: the 48kHz granule division is only valid for Opus
                // (RFC 7845). Vorbis granules are at the file's own sample
                // rate; returning 0 lets MediaExtractor handle those correctly.
                val opusHead = readOpusHead(raf) ?: return 0.0
                // The last page carries the total sample count in its granule
                // position. Search from the end for the capture pattern; the
                // last ~64KB is always enough (max Ogg page is ~65307 bytes).
                val tailSize = minOf(65536L, file.length()).toInt()
                val tail = ByteArray(tailSize)
                raf.seek(file.length() - tailSize)
                raf.readFully(tail)
                var lastPage = -1
                var i = tailSize - 5
                while (i >= 0) {
                    if (matchesOggCapturePattern(tail, i)) {
                        lastPage = i
                        break
                    }
                    i--
                }
                if (lastPage < 0 || lastPage + OGG_GRANULE_OFFSET + 8 > tailSize) return 0.0
                var granuleValue = 0L
                for (b in 7 downTo 0) {
                    granuleValue = (granuleValue shl 8) or
                        (tail[lastPage + OGG_GRANULE_OFFSET + b].toLong() and 0xFF)
                }
                if (granuleValue <= opusHead.preSkipSamples) return 0.0
                val duration = (granuleValue - opusHead.preSkipSamples) / OPUS_CLOCK_HZ.toDouble()
                // Sanity clamp: a payload false-positive of the capture
                // pattern, or a corrupt last page, can assemble a huge
                // granule that would hard-refuse a transcribable file via the
                // duration ceilings. Anything past a day is garbage; a
                // bitrate-plausibility bound would be wrong for VBR silence,
                // which Opus encodes far under 6 kbps.
                if (duration > MAX_SANE_GRANULE_SECONDS) return 0.0
                duration
            }
        } catch (e: Exception) {
            Log.d(TAG, "Ogg granule read failed for $inputPath: ${e.message}")
            0.0
        }
    }

    /** The OpusHead sniff result: null when the file is not Ogg Opus. */
    private class OpusHeadInfo(val preSkipSamples: Int)

    /**
     * Reads the first Ogg page's OpusHead. The payload starts AFTER the page
     * header AND its lacing table (27 + page_segments bytes): for real Opus
     * files the first page has one segment, so the magic sits at offset 28,
     * not 27. Checking a fixed 27 made this gate reject every real file
     * (GH #91 regression found 2026-09-11), silently disabling the granule
     * reader in favor of the buggy tag path. RFC 7845 puts OpusHead first in
     * the stream, but does not cap the first page's segment count, so the
     * window holds the header, the full 255-entry lacing table, and the
     * OpusHead fields up to pre-skip (packet bytes 10-11).
     */
    private fun readOpusHead(raf: RandomAccessFile): OpusHeadInfo? {
        raf.seek(0)
        val header = ByteArray(OGG_PAGE_HEADER_SIZE + 255 + 12)
        val read = raf.read(header)
        if (!matchesOggCapturePattern(header, 0)) return null
        val payloadStart = OGG_PAGE_HEADER_SIZE +
            (header[OGG_SEGMENT_COUNT_OFFSET].toInt() and 0xFF)
        if (payloadStart + 12 > read) return null
        if (String(header, payloadStart, 8, Charsets.US_ASCII) != "OpusHead") return null
        val preSkip = (header[payloadStart + 10].toInt() and 0xFF) or
            ((header[payloadStart + 11].toInt() and 0xFF) shl 8)
        return OpusHeadInfo(preSkip)
    }

    /** The Ogg capture pattern at [offset]: "OggS" plus the always-zero version byte. */
    private fun matchesOggCapturePattern(bytes: ByteArray, offset: Int): Boolean =
        offset >= 0 && bytes.size >= offset + 5 &&
            bytes[offset] == 'O'.code.toByte() && bytes[offset + 1] == 'g'.code.toByte() &&
            bytes[offset + 2] == 'g'.code.toByte() && bytes[offset + 3] == 'S'.code.toByte() &&
            bytes[offset + 4] == 0.toByte()

    /**
     * MediaExtractor's KEY_DURATION from the audio track format. Can be wrong
     * for Opus-in-Ogg (GH #91), which is why [getAudioDuration] tries the
     * granule position first.
     */
    internal fun getMediaExtractorDuration(inputPath: String): Double {
        return try {
            val extractor = MediaExtractor()
            extractor.setDataSource(inputPath)

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    val durationUs = format.getLong(MediaFormat.KEY_DURATION)
                    extractor.release()
                    return durationUs / 1_000_000.0
                }
            }

            extractor.release()
            0.0
        } catch (e: Exception) {
            Log.e(TAG, "Error getting audio duration", e)
            0.0
        }
    }

    /**
     * Cancels any ongoing operations (no-op for MediaCodec implementation).
     */
    fun cancelAll() {
        // No-op - MediaCodec operations are synchronous
    }

    /**
     * Gets audio info for debugging.
     */
    fun getAudioInfo(inputPath: String): String {
        try {
            val extractor = MediaExtractor()
            extractor.setDataSource(inputPath)

            val info = StringBuilder()
            info.append("Tracks: ${extractor.trackCount}\n")

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                info.append("Track $i: ${format.getString(MediaFormat.KEY_MIME)}\n")
                if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    info.append("  Sample rate: ${format.getInteger(MediaFormat.KEY_SAMPLE_RATE)}\n")
                }
                if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    info.append("  Channels: ${format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)}\n")
                }
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    val durationUs = format.getLong(MediaFormat.KEY_DURATION)
                    info.append("  Duration: ${durationUs / 1_000_000.0}s\n")
                }
            }

            extractor.release()
            return info.toString()
        } catch (e: Exception) {
            return "Error getting audio info: ${e.message}"
        }
    }
}
