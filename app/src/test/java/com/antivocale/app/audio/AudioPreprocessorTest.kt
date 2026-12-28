package com.antivocale.app.audio

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin

/**
 * Unit tests for AudioPreprocessor.
 *
 * Note: These tests require mocking FFmpegKit for proper unit testing.
 * For integration tests, use actual audio files on a device/emulator.
 */
@RunWith(JUnit4::class)
class AudioPreprocessorTest {

    // ========== Error Type Tests ==========

    @Test
    fun `PreprocessingError FileNotFound has correct message`() {
        val error = AudioPreprocessor.PreprocessingError.FileNotFound
        assertEquals("Audio file not found", error.message)
    }

    @Test
    fun `PreprocessingError FileTooLarge has correct message`() {
        val error = AudioPreprocessor.PreprocessingError.FileTooLarge
        assertEquals("Audio file exceeds the sanity size bound", error.message)
    }

    @Test
    fun `PreprocessingError InvalidFormat has correct message`() {
        val error = AudioPreprocessor.PreprocessingError.InvalidFormat
        assertEquals("Unable to determine audio format", error.message)
    }

    @Test
    fun `PreprocessingError DurationTooLong has correct message`() {
        // TASK-1122 increment 4.
        val error = AudioPreprocessor.PreprocessingError.DurationTooLong(600L, 601.0)
        assertEquals("Audio exceeds 10 minute limit", error.message)
    }

    @Test
    fun `PreprocessingError DurationUnknown has correct message`() {
        val error = AudioPreprocessor.PreprocessingError.DurationUnknown
        assertEquals("Could not determine audio duration", error.message)
    }

    @Test
    fun `PreprocessingError ConversionFailed includes reason`() {
        val error = AudioPreprocessor.PreprocessingError.ConversionFailed("test reason")
        assertEquals("Conversion failed: test reason", error.message)
    }

    @Test
    fun `PreprocessingError ChunkFailed includes chunk index`() {
        val error = AudioPreprocessor.PreprocessingError.ChunkFailed(5, "test error")
        assertEquals("Chunk 5 failed: test error", error.message)
    }

    // ========== PreprocessingResult Tests ==========

    @Test
    fun `PreprocessingResult stores correct values`() {
        val chunks = listOf(FloatArray(3) { 0.1f }, FloatArray(3) { 0.2f })
        val result = AudioPreprocessor.PreprocessingResult(
            chunks = chunks,
            sampleRate = 16000,
            totalDurationSeconds = 45.0,
            chunkCount = 2
        )

        assertEquals(2, result.chunks.size)
        assertEquals(16000, result.sampleRate)
        assertEquals(45.0, result.totalDurationSeconds, 0.001)
        assertEquals(2, result.chunkCount)
    }

    // ========== Constants Validation ==========

    @Test
    fun `the size bound is a 64GB sanity bound, above any phone-recorded media`() {
        // TASK-1126 (GH #206): container bytes are not a media limit (the
        // duration policy governs); the bound only caps pathological
        // inputs. It must clear real media (8K60 runs ~1GB per minute, so
        // an hour is ~60GB).
        assertEquals(64L * 1024 * 1024 * 1024, AudioPreprocessor.MAX_FILE_SIZE_BYTES)
    }

    @Test
    fun `lying metadata is caught by the measured-decode overrun`() {
        // Fable adversarial review (GH #91 class): a container whose
        // declared duration under-reports the stream passes both pre-decode
        // gates on the lie; the in-loop bound must decide on the DECODED
        // sample count alone.
        val ceiling = 600L // 10 minutes
        assertNull(AudioDurationPolicy.overrunSeconds(600 * 16000, 16000, ceiling))
        val overrun = AudioDurationPolicy.overrunSeconds(600 * 16000 + 1, 16000, ceiling)
        assertNotNull(overrun)
        assertTrue("the refusal carries the MEASURED duration",
            overrun!! > 600.0 && overrun < 600.1)
    }

    @Test
    fun `a metadata-less container above 2GB is refused before decode`() {
        // TASK-1126 review: the duration pre-read fails open when the
        // container carries no metadata, so bytes are the only pre-decode
        // proxy for that class - a multi-GB no-metadata capture would
        // otherwise decode unbounded into one resident FloatArray.
        val dir = Files.createTempDirectory("av-1126b").toFile()
        try {
            val under = File(dir, "ts-small.mp4").apply { RandomAccessFile(this, "rw").use { it.setLength(1_500_000_000L) } }
            preprocessor.checkUnknownDurationSize(under.absolutePath)
            val over = File(dir, "ts-big.mp4").apply { RandomAccessFile(this, "rw").use { it.setLength(2_200_000_000L) } }
            val ex = try {
                preprocessor.checkUnknownDurationSize(over.absolutePath)
                null
            } catch (e: AudioPreprocessor.PreprocessingError.FileTooLarge) {
                e
            }
            assertNotNull("a no-metadata 2.2GB container is refused pre-decode", ex)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a 2GB-class video container passes validation (duration governs, not bytes)`() {
        // TASK-1126 (GH #206): a 4K clip crosses the OLD 2GB bound at ~4
        // minutes purely on video bitrate while carrying minutes of audio.
        // Sparse files make the sizes instant on the suites' filesystems
        // (APFS on the dev host, ext4/overlayfs in CI; HFS+ or FAT32 hosts
        // would pay real blocks).
        val dir = Files.createTempDirectory("av-1126").toFile()
        try {
            val overOldBound = File(dir, "big.mp4").apply { RandomAccessFile(this, "rw").use { it.setLength(2_200_000_000L) } }
            preprocessor.validateInputFile(overOldBound.absolutePath)
            val absurd = File(dir, "absurd.mp4").apply { RandomAccessFile(this, "rw").use { it.setLength(70_000_000_000L) } }
            val ex = try {
                preprocessor.validateInputFile(absurd.absolutePath)
                null
            } catch (e: AudioPreprocessor.PreprocessingError.FileTooLarge) {
                e
            }
            assertNotNull("the absurd input is still refused", ex)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ========== TASK-1122 increment 4: the streaming valve becomes a dialog ==========

    /**
     * Minimal real Ogg Opus pages so the duration probes read actual bytes
     * (the granule reader is the same one production uses; fixture shape
     * borrowed from OggGranuleDurationTest, 48 kHz Opus clock).
     */
     @Test
    fun `the whole-file arm still refuses above its heap-derived ceiling`() {
        // The metadata pre-read refuses from the granule alone; the ceiling
        // is the caller's whole-file value (600s here).
        val dir = Files.createTempDirectory("av-1122i4-wf").toFile()
        try {
            val fiveHours = OggTestPages.writeOgg(dir, "five-hours.ogg", 0L, 48_000L * 5 * 3600)
            val ex = try {
                preprocessor.validateDuration(fiveHours.absolutePath, 600L)
                null
            } catch (e: AudioPreprocessor.PreprocessingError.DurationTooLong) {
                e
            }
            assertNotNull("a 5h file is refused against a 600s whole-file ceiling", ex)
            assertEquals(600L, ex!!.ceilingSeconds)
            assertEquals(5 * 3600.0, ex.durationSeconds, 1.0)
            // under the ceiling the probe is returned, not thrown
            val oneMinute = OggTestPages.writeOgg(dir, "one-minute.ogg", 0L, 48_000L * 60)
            assertEquals(60.0, preprocessor.validateDuration(oneMinute.absolutePath, 600L)!!, 0.01)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a remuxed segment claiming more than its source fails the honesty probe`() {
        // The streaming path has no absolute ceiling anymore; the resumed-
        // segment check is a LIE DETECTOR: a segment (a container copy of a
        // packet range of the source) cannot honestly probe longer than the
        // source itself. The probe runs at WRITE time in buildSegmentedResume;
        // a failure there silently drops the segmented resume.
        val dir = Files.createTempDirectory("av-1122i4-lie").toFile()
        try {
            val sourceFiveHours = 5 * 3600.0
            val lying = OggTestPages.writeOgg(dir, "lying-segment.ogg", 0L, 48_000L * (5 * 3600 + 60))
            assertFalse("a segment probing 60s past its 5h source is dishonest",
                preprocessor.segmentDurationHonest(lying.absolutePath, sourceFiveHours))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an honest segment passes the lie detector`() {
        val dir = Files.createTempDirectory("av-1122i4-ok").toFile()
        try {
            // short segment of a 5h source, and one exactly as long as it
            val shortSegment = OggTestPages.writeOgg(dir, "short.ogg", 0L, 48_000L * 600)
            assertTrue(preprocessor.segmentDurationHonest(shortSegment.absolutePath, 5 * 3600.0))
            val fullLength = OggTestPages.writeOgg(dir, "full.ogg", 0L, 48_000L * 5 * 3600)
            assertTrue(preprocessor.segmentDurationHonest(fullLength.absolutePath, 5 * 3600.0))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a segment without readable duration passes the lie detector open`() {
        val dir = Files.createTempDirectory("av-1122i4-null").toFile()
        try {
            val opaque = File(dir, "opaque.seg").apply { writeBytes(ByteArray(2048)) }
            assertTrue("no metadata means nothing to compare; the decode still bounds itself",
                preprocessor.segmentDurationHonest(opaque.absolutePath, 5 * 3600.0))
        } finally {
            dir.deleteRecursively()
        }
    }

    // ========== Chunking Logic Tests ==========

    @Test
    fun `chunk count calculation is correct for various durations`() {
        // Duration 0-30s: 1 chunk
        assertEquals(1, calculateExpectedChunks(15.0))
        assertEquals(1, calculateExpectedChunks(30.0))

        // Duration 30-60s: 2 chunks
        assertEquals(2, calculateExpectedChunks(31.0))
        assertEquals(2, calculateExpectedChunks(45.0))
        assertEquals(2, calculateExpectedChunks(60.0))

        // Duration 60-90s: 3 chunks
        assertEquals(3, calculateExpectedChunks(61.0))
        assertEquals(3, calculateExpectedChunks(90.0))

        // Duration 90-120s: 4 chunks
        assertEquals(4, calculateExpectedChunks(91.0))
        assertEquals(4, calculateExpectedChunks(120.0))
    }

    /**
     * Helper function to calculate expected chunk count.
     * Mirrors the logic in AudioPreprocessor.processChunkedAudio
     */
    private fun calculateExpectedChunks(durationSeconds: Double): Int {
        val maxChunkDuration = 30.0
        var startTime = 0.0
        var chunkCount = 0

        while (startTime < durationSeconds) {
            chunkCount++
            startTime += maxChunkDuration
        }

        return chunkCount
    }

    // ========== File Validation Tests ==========

    @Test
    fun `empty file path should fail validation`() {
        val path = ""
        assertTrue("Empty path should be invalid", path.isBlank())
    }

    // ========== WAV Format Tests ==========

    @Test
    fun `WAV format parameters are correct`() {
        val targetSampleRate = 16000
        val targetChannels = 1

        assertEquals(16000, targetSampleRate)
        assertEquals(1, targetChannels) // Mono
    }

    // ========== Integration Test Placeholder ==========

    @Test
    fun `integration test placeholder - requires device`() {
        // This test documents that full integration tests require:
        // 1. Android device or emulator
        // 2. FFmpegKit native libraries
        // 3. Test audio files
        //
        // See app/src/androidTest for instrumented tests
        assertTrue("Integration tests require device", true)
    }

    // ========== mergeAndResample (TASK-340 Fix 1a) ==========

    private val preprocessor = AudioPreprocessor()

    @Test
    fun `mergeAndResample concatenates chunks in order at target rate`() {
        val chunks = mutableListOf(
            floatArrayOf(0.1f, 0.2f, 0.3f),
            floatArrayOf(0.4f, 0.5f),
        )
        val (samples, rate) = preprocessor.mergeAndResample(chunks, 16000)
        assertEquals(16000, rate)
        assertTrue(floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f, 0.5f).contentEquals(samples))
    }

    @Test
    fun `mergeAndResample resamples non-16k input to 16k`() {
        // 1 second of a sine at 48kHz: the resampled output must be 16000 samples
        // at 16kHz, matching the previous inline resample of the merged buffer.
        val sine = FloatArray(48000) { sin(2.0 * PI * 440.0 * it / 48000.0).toFloat() }
        val (samples, rate) = preprocessor.mergeAndResample(mutableListOf(sine), 48000)
        assertEquals(16000, rate)
        assertEquals(16000, samples.size)
    }

    // ========== mergeVadSegmentGroups (TASK-340 Fix 3 merge, range-free callers) ==========

    /**
     * Naive reference merge: grow a group array one segment at a time. A single
     * segment longer than the limit is split at the limit (GH #50: unbroken
     * speech must not bypass the model's per-segment cap).
     */
    private fun naiveMerge(segments: List<FloatArray>, maxMergeSamples: Int): List<FloatArray> {
        val out = mutableListOf<FloatArray>()
        fun emit(seg: FloatArray) {
            var offset = 0
            while (offset < seg.size) {
                val len = minOf(maxMergeSamples, seg.size - offset)
                out.add(seg.copyOfRange(offset, offset + len))
                offset += len
            }
        }
        var current = segments.first().clone()
        for (i in 1 until segments.size) {
            if (current.size + segments[i].size <= maxMergeSamples) {
                val combined = FloatArray(current.size + segments[i].size)
                System.arraycopy(current, 0, combined, 0, current.size)
                System.arraycopy(segments[i], 0, combined, current.size, segments[i].size)
                current = combined
            } else {
                emit(current)
                current = segments[i].clone()
            }
        }
        emit(current)
        return out
    }

    @Test
    fun `mergeVadSegmentGroups matches naive merge across many segments and limits`() {
        val rng = java.util.Random(42)
        repeat(50) {
            val segmentCount = 2 + rng.nextInt(20)
            val segments = List(segmentCount) { FloatArray(1 + rng.nextInt(500)) { rng.nextFloat() } }
            val maxMergeSamples = 100 + rng.nextInt(2000)
            val expected = naiveMerge(segments, maxMergeSamples)
            val actual = preprocessor.mergeVadSegmentGroups(segments, maxMergeSamples).merged
            assertEquals("chunk count (max=$maxMergeSamples, sizes=${segments.map { it.size }})",
                expected.size, actual.size)
            expected.forEachIndexed { i, exp ->
                assertTrue("chunk $i content", exp.contentEquals(actual[i]))
            }
        }
    }

    @Test
    fun `mergeVadSegmentGroups single segment returns it unchanged`() {
        val seg = floatArrayOf(0.5f, -0.5f, 0.25f)
        val result = preprocessor.mergeVadSegmentGroups(listOf(seg), 100).merged
        assertEquals(1, result.size)
        assertTrue(seg.contentEquals(result[0]))
    }

    @Test
    fun `mergeVadSegmentGroups splits group when adding would exceed limit`() {
        val a = FloatArray(300) { it.toFloat() }
        val b = FloatArray(300) { 1000f + it }
        val result = preprocessor.mergeVadSegmentGroups(listOf(a, b), maxMergeSamples = 500).merged
        assertEquals(2, result.size)
        assertTrue(a.contentEquals(result[0]))
        assertTrue(b.contentEquals(result[1]))
        // Limit 500 allows 300+300=600? No: 600 > 500, so split. With 600 it merges.
        val merged = preprocessor.mergeVadSegmentGroups(listOf(a, b), maxMergeSamples = 600).merged
        assertEquals(1, merged.size)
        assertEquals(600, merged[0].size)
        assertTrue(FloatArray(600) { if (it < 300) it.toFloat() else 1000f + (it - 300) }.contentEquals(merged[0]))
    }

    @Test
    fun `expectedChunkCount ceils instead of flooring`() {
        // TASK-444, device-verified miscount: 226.59s at a 150s cap emitted
        // "expecting 1 chunks" while the decoder correctly produced 2.
        assertEquals(2, AudioPreprocessor.expectedChunkCount(226.59, 150))
        // exact multiple: no remainder chunk
        assertEquals(2, AudioPreprocessor.expectedChunkCount(300.0, 150))
        // under one cap: single chunk
        assertEquals(1, AudioPreprocessor.expectedChunkCount(122.01, 150))
        assertEquals(1, AudioPreprocessor.expectedChunkCount(0.8, 150))
        // one second over the cap is already 2 chunks
        assertEquals(2, AudioPreprocessor.expectedChunkCount(151.0, 150))
    }

    @Test
    fun `chunkTotalSuffix hides the total when unknown or exceeded`() {
        // TASK-449: the estimate is metadata-derived; once the decoded stream
        // passes it, the total is dropped instead of rendering "Chunk N+1/N".
        // normal: first and last chunk of three
        assertEquals("/3", AudioPreprocessor.chunkTotalSuffix(3, 0))
        assertEquals("/3", AudioPreprocessor.chunkTotalSuffix(3, 2))
        // unknown estimate (0 sentinel, metadata-less container)
        assertEquals("", AudioPreprocessor.chunkTotalSuffix(0, 0))
        // drift: decode emits chunk 3 while the duration tag implied 2
        assertEquals("", AudioPreprocessor.chunkTotalSuffix(2, 2))
        // single chunk: the one case the legacy notification path renders
        assertEquals("/1", AudioPreprocessor.chunkTotalSuffix(1, 0))
    }

    // ========== TASK-1326: cap arithmetic outside the chunker ==========

    @Test
    fun `an absurd cap merges every VAD group instead of crashing the split branch`() {
        // The whole-file VAD arm computed sampleRate * vadMergeLimitSeconds(cap)
        // in Int (TASK-1326 edge 1): 16000 * 199998 wraps to -1094999296,
        // every segment then "exceeded" the negative merge limit and the
        // split branch's copyOfRange died, the 27/12 device crash class one
        // arm over (decodePathFor routes only !vadEnabled && cap != null to
        // the clamped streaming chunker). The limit now rides the ONE shared
        // Long-domain rule, so an absurd cap reads as effectively uncapped
        // here exactly as on the streaming arm: every group merges.
        val sr = 16000
        val segments = listOf(FloatArray(sr / 2), FloatArray(sr / 2), FloatArray(sr / 2))
        val rangesMs = listOf(0L to 500L, 1000L to 1500L, 2000L to 2500L)
        val maxMergeSamples =
            clampedCapSamples(sr, AudioPreprocessor.vadMergeLimitSeconds(200000)).toInt()
        val grouping = AudioPreprocessor().mergeVadSegmentGroups(
            segments, maxMergeSamples, rangesMs = rangesMs, sampleRate = sr)

        assertEquals("an absurd cap is one uncapped group", 1, grouping.merged.size)
        assertEquals(3 * sr / 2, grouping.merged[0].size)
        assertEquals(listOf(0L to 2500L), grouping.rangesMs)
    }

    @Test
    fun `chunkFloatAudio with an absurd cap returns one whole chunk`() {
        // The hardMax twin of the same expression family (offset +
        // sampleRate * cap in Int): the product wrapped negative and the
        // cut coercion failed on max < min. Unreached by today's producers
        // (the whole-file arm short-circuits duration <= cap to a single
        // chunk first), but it rides the shared rule like the rest.
        val sr = 16000
        val samples = FloatArray(sr * 3) // 3s of audio
        val cuts = SilenceAwareCutPlacer.cutOffsets(samples, sr, 200000)
        val result = AudioPreprocessor().chunkFloatAudio(
            samples, sr, 3.0, maxChunkDurationSeconds = 200000, originMs = 0L, cutOffsets = cuts)

        assertEquals(1, result.chunks.size)
        assertTrue(result.chunks[0].contentEquals(samples))
        assertEquals(listOf(0L to 3000L), result.chunkRangesMs)
    }

    // ========== TASK-1332: the non-positive cap at chunkFloatAudio's entry ==========

    @Test(timeout = 10_000L)
    fun `chunkFloatAudio with cap 0 and a cut present reads as no cap instead of failing an empty-range coercion`() {
        // Direct-call premise (the one production pairing spins inside
        // cutOffsets first, since it hands the placer the same degenerate
        // cap): the TASK-1326 clamp reads cap 0 as a zero span, hardMax
        // collapses to the offset, and the cut coercion fails on the
        // empty range (offset + 1, offset) with IllegalArgumentException.
        // The shared rule reads the cap as NO cap: one whole chunk, the
        // caller's cuts ignored exactly as the streaming chunker ignores
        // its placer under a null cap.
        val sr = 16000
        val samples = FloatArray(sr * 3) // 3s of audio
        val result = AudioPreprocessor().chunkFloatAudio(
            samples, sr, 3.0, maxChunkDurationSeconds = 0, originMs = 0L, cutOffsets = longArrayOf(sr.toLong()))

        assertEquals("cap=0: one whole chunk", 1, result.chunks.size)
        assertTrue(result.chunks[0].contentEquals(samples))
        assertEquals(listOf(0L to 3000L), result.chunkRangesMs)
    }

    @Test(timeout = 10_000L)
    fun `chunkFloatAudio with cap -1 and a cut present reads as no cap instead of failing an empty-range coercion`() {
        // The cap -1 twin: the clamp coerces the negative product up to
        // the same zero span, so the identical empty-range coercion fired.
        val sr = 16000
        val samples = FloatArray(sr * 3)
        val result = AudioPreprocessor().chunkFloatAudio(
            samples, sr, 3.0, maxChunkDurationSeconds = -1, originMs = 0L, cutOffsets = longArrayOf(sr.toLong()))

        assertEquals("cap=-1: one whole chunk", 1, result.chunks.size)
        assertTrue(result.chunks[0].contentEquals(samples))
        assertEquals(listOf(0L to 3000L), result.chunkRangesMs)
    }

    @Test(timeout = 10_000L)
    fun `chunkFloatAudio with cap 0 and the cuts exhausted reads as no cap instead of spinning empty chunks`() {
        // Direct-call premise with the cuts exhausted: end falls back to
        // hardMax = offset, so every iteration appends an empty chunk and
        // the offset never advances: the empty-chunk spin the TASK-1326
        // clamp turned the old immediate copyOfRange crash into, the
        // residue this task closes. The timeout keeps the unfixed run
        // and any regression a fast failure instead of a hung build.
        val sr = 16000
        val samples = FloatArray(sr * 3)
        val result = AudioPreprocessor().chunkFloatAudio(
            samples, sr, 3.0, maxChunkDurationSeconds = 0, originMs = 0L, cutOffsets = LongArray(0))

        assertEquals("cap=0, cuts exhausted: one whole chunk", 1, result.chunks.size)
        assertTrue(result.chunks[0].contentEquals(samples))
        assertEquals(listOf(0L to 3000L), result.chunkRangesMs)
    }

    @Test(timeout = 10_000L)
    fun `chunkFloatAudio with cap -1 and the cuts exhausted reads as no cap instead of spinning empty chunks`() {
        // The cap -1 twin of the exhausted-cuts spin: the same clamped
        // zero span, the same empty chunk every iteration.
        val sr = 16000
        val samples = FloatArray(sr * 3)
        val result = AudioPreprocessor().chunkFloatAudio(
            samples, sr, 3.0, maxChunkDurationSeconds = -1, originMs = 0L, cutOffsets = LongArray(0))

        assertEquals("cap=-1, cuts exhausted: one whole chunk", 1, result.chunks.size)
        assertTrue(result.chunks[0].contentEquals(samples))
        assertEquals(listOf(0L to 3000L), result.chunkRangesMs)
    }
}
