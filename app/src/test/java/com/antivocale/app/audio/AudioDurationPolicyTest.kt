package com.antivocale.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDurationPolicyTest {

    // 3 * 64KiB/s peak budget; the admission-formula denominator
    private val denom = 3L * 64 * 1024L

    @Test
    fun `streaming ceiling is unbounded regardless of memory`() {
        // TASK-1122 increment 4 (GH #190): see STREAM_NO_CEILING_SECONDS.
        assertEquals(Long.MAX_VALUE, AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.STREAMING, 1L shl 30, 256L * 1024 * 1024))
        assertEquals(Long.MAX_VALUE, AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.STREAMING, null, null))
        assertEquals(Long.MAX_VALUE, AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.STREAMING, 0L, 0L))
    }

    @Test
    fun `whole-file ceiling is heap-bound on typical devices`() {
        // 512MB heap, RAM plentiful: budget = min(ram/4, heap/2) = 256MiB
        val ram = 8L * 1024 * 1024 * 1024
        val heap512 = 512L * 1024 * 1024
        val expected = (heap512 / 2) / denom   // 1365s = ~22.8 min
        assertEquals(expected, AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM, ram, heap512))
        // 256MB heap -> 682s = ~11.4 min
        val heap256 = 256L * 1024 * 1024
        assertEquals((heap256 / 2) / denom, AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM, ram, heap256))
    }

    @Test
    fun `whole-file ceiling is RAM-bound on a low-RAM device with a big heap`() {
        val ram = 512L * 1024 * 1024        // ram/4 = 128MiB
        val heap = 512L * 1024 * 1024       // heap/2 = 256MiB; RAM binds
        assertEquals((ram / 4) / denom, AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM, ram, heap))
    }

    @Test
    fun `clamp bounds hold on both sides`() {
        val tiny = AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM, 128L shl 20, 128L shl 20)
        assertEquals(AudioDurationPolicy.VAD_MIN_SECONDS, tiny)
        // The clamp binds only when the memory budget exceeds it: with
        // the 4h ceiling, the old 4GiB heap fixture computes ~10922s
        // (below the clamp), so the heap doubles to make the budget
        // ~21845s and prove the clamp still caps.
        val huge = AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM, 32L shl 30, 8L shl 30)
        assertEquals(AudioDurationPolicy.VAD_MAX_SECONDS, huge)
    }

    @Test
    fun `fail-open on unreadable memory is the 600s floor`() {
        assertEquals(600L, AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM, null, 512L shl 20))
        assertEquals(600L, AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM, 8L shl 30, null))
        assertEquals(600L, AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM, 0L, 0L))
    }

    /**
     * The heap-only whole-file bound the TASK-1130 terminal/retry split
     * classifies against: identical arithmetic to [ceilingSeconds] minus
     * the RAM half of the min(), so it is a per-device constant (the
     * dalvik heap limit never moves for the process's life).
     */
    @Test
    fun `heap-only ceiling is the heap half of the whole-file bound`() {
        // 512MB heap: heap/2 = 256MiB over 3 PCM copies = 1365s (~22.8 min).
        assertEquals(
            (512L * 1024 * 1024 / 2) / denom,
            AudioDurationPolicy.heapOnlyCeilingSeconds(512L * 1024 * 1024))
        // The real-device shape the split exists for: combined ceiling
        // 1365s, heap-only ceiling 1365s, and only pressure moves the
        // combined one DOWN.
        assertEquals(
            AudioDurationPolicy.heapOnlyCeilingSeconds(512L * 1024 * 1024),
            AudioDurationPolicy.ceilingSeconds(
                AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM,
                8L * 1024 * 1024 * 1024, 512L * 1024 * 1024))
    }

    @Test
    fun `heap-only ceiling clamps to the same floor and top as the combined ceiling`() {
        assertEquals(
            AudioDurationPolicy.VAD_MIN_SECONDS,
            AudioDurationPolicy.heapOnlyCeilingSeconds(128L shl 20))
        assertEquals(
            AudioDurationPolicy.VAD_MAX_SECONDS,
            AudioDurationPolicy.heapOnlyCeilingSeconds(8L shl 30))
    }

    @Test
    fun `heap-only ceiling is null on an unreadable heap`() {
        // Fail-open SHAPE, not a number: with no heap reading there is no
        // stable bound to classify a refusal against, so the caller must
        // treat every duration refusal as retryable instead of guessing.
        assertNull(AudioDurationPolicy.heapOnlyCeilingSeconds(null))
        assertNull(AudioDurationPolicy.heapOnlyCeilingSeconds(0L))
    }

    @Test
    fun `heap-only ceiling never sits below the combined ceiling`() {
        // min(ram/4, heap/2) <= heap/2 under the same clamps, so the
        // retry band (combined, stable] is never empty-by-inversion: a
        // duration between the two is refused only while RAM is tight.
        val heap = 512L * 1024 * 1024
        val stable = AudioDurationPolicy.heapOnlyCeilingSeconds(heap)!!
        assertTrue(AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM, 512L * 1024 * 1024, heap) <= stable)
        assertTrue(AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM, 8L * 1024 * 1024 * 1024, heap) <= stable)
    }

    @Test
    fun `estimate tiering prefers the device calibration`() {
        // calibration-sufficient (CalibrationProfile.hasEstimate): measured value
        // wins even when slower than the fallback
        val measured = 250f   // ms per second of audio (RTF 0.25)
        assertEquals(measured, AudioDurationPolicy.resolveEstimateMsPerSec(measured, true, 1000f / 15f))
        // not calibration-sufficient: family fallback (rtf 15 => 1000/15 ms per second)
        assertEquals(1000f / 15f, AudioDurationPolicy.resolveEstimateMsPerSec(measured, false, 15f))
        assertEquals(1000f / 15f, AudioDurationPolicy.resolveEstimateMsPerSec(null, false, 15f))
        assertEquals(1000f / 15f, AudioDurationPolicy.resolveEstimateMsPerSec(null, true, 15f))
        // a degenerate fallback RTF must not yield Infinity (review finding 8)
        assertEquals(1000f / 0.001f, AudioDurationPolicy.resolveEstimateMsPerSec(null, false, 0f))
    }

    @Test
    fun `warn decision truth table on the whole-file ceiling`() {
        // The only ceiling that still refuses: the whole-file memory bound.
        // A big-heap value above the warn threshold, so the dialog range is
        // non-empty (on a small-heap device every 30min+ whole-file run sits
        // in the refusal range and the dialog belongs to the streaming path).
        val ceiling = 3600L
        val est = 1000f / 15f   // Parakeet cold: 45 min audio -> ~3 min estimate
        // below threshold: no dialog
        assertFalse(AudioDurationPolicy.warnDecision(1700L, ceiling, est, true).showDialog)
        // above threshold + dialog-capable: dialog, estimate rounded UP to the minute
        val d = AudioDurationPolicy.warnDecision(2700L, ceiling, est, true)
        assertTrue(d.showDialog); assertEquals(3L, d.estimateMinutes)
        assertEquals(45L, d.durationMinutes)
        // exactly at the ceiling: still transcribed (refusal is strictly above),
        // so the advisory must show
        assertTrue(AudioDurationPolicy.warnDecision(ceiling, ceiling, est, true).showDialog)
        // headless: never a dialog
        assertFalse(AudioDurationPolicy.warnDecision(2700L, ceiling, est, false).showDialog)
        // above ceiling: NO dialog (the whole-file pre-read refusal carries
        // the actionable message; a dialog would promise a refusal)
        assertFalse(AudioDurationPolicy.warnDecision(
            ceiling + 600L, ceiling, est, true).showDialog)
    }

    @Test
    fun `warn decision on the unbounded streaming ceiling covers every marathon`() {
        // TASK-1122 increment 4 (GH #190): above the old 4h valve the dialog,
        // not a refusal. 5h and 12h both show with a sane estimate.
        val est = 1000f / 15f   // RTF 15: 1h of audio -> 4 min of compute
        val fiveHours = AudioDurationPolicy.warnDecision(5 * 3600L, Long.MAX_VALUE, est, true)
        assertTrue(fiveHours.showDialog)
        assertEquals(20L, fiveHours.estimateMinutes)
        assertEquals(300L, fiveHours.durationMinutes)
        val twelveHours = AudioDurationPolicy.warnDecision(12 * 3600L, Long.MAX_VALUE, est, true)
        assertTrue(twelveHours.showDialog)
        assertEquals(48L, twelveHours.estimateMinutes)
        assertEquals(720L, twelveHours.durationMinutes)
        // the threshold edge itself is unchanged on this ceiling too
        assertFalse(AudioDurationPolicy.warnDecision(
            AudioDurationPolicy.WARN_THRESHOLD_SECONDS, Long.MAX_VALUE, est, true).showDialog)
    }

    @Test
    fun `decodePathFor mirrors the usePipeline rule`() {
        assertEquals(AudioDurationPolicy.DecodePath.STREAMING,
            AudioDurationPolicy.decodePathFor(vadEnabled = false, maxChunkDurationSeconds = 30))
        assertEquals(AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM,
            AudioDurationPolicy.decodePathFor(vadEnabled = true, maxChunkDurationSeconds = 30))
        assertEquals(AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM,
            AudioDurationPolicy.decodePathFor(vadEnabled = false, maxChunkDurationSeconds = null))
    }

    @Test
    fun `streamingChunkSeconds returns the cap only on the streaming path`() {
        assertEquals(30, AudioDurationPolicy.streamingChunkSeconds(vadEnabled = false, maxChunkDurationSeconds = 30))
        assertNull(AudioDurationPolicy.streamingChunkSeconds(vadEnabled = true, maxChunkDurationSeconds = 30))
        assertNull(AudioDurationPolicy.streamingChunkSeconds(vadEnabled = false, maxChunkDurationSeconds = null))
    }

    @Test
    fun `estimate rounds up to the minute`() {
        // 31 min audio at RTF 15 => 124s = 2.07 min -> 3
        assertEquals(3L, AudioDurationPolicy.warnDecision(
            1860L, Long.MAX_VALUE, 1000f / 15f, true).estimateMinutes)
    }

    @Test
    fun `shouldFallBackToStreaming fires for any duration above the whole-file ceiling`() {
        // TASK-450: Tim's case. 12 minutes of call audio, an 11-minute VAD
        // ceiling on his phone. Backend capability is gated by the orchestrator
        // around this call (a chunk cap and no forced VAD-aligned chunking);
        // this predicate owns the duration facts only.
        assertTrue(AudioDurationPolicy.shouldFallBackToStreaming(720.0, 660L))
        // within the VAD ceiling: no refusal to escape, no fallback
        assertFalse(AudioDurationPolicy.shouldFallBackToStreaming(660.0, 660L))
        // TASK-1122 increment 4 (GH #190): the streaming path refuses no
        // duration, so the old upper conjunct is gone: 4h+ and marathon
        // lengths all stream instead of refusing
        assertTrue(AudioDurationPolicy.shouldFallBackToStreaming(14500.0, 660L))
        assertTrue(AudioDurationPolicy.shouldFallBackToStreaming(100_000.0, 660L))
        // unreadable metadata: whole-file path, post-decode backstop still guards
        assertFalse(AudioDurationPolicy.shouldFallBackToStreaming(0.0, 660L))
    }

    /** TASK-728: the runtime retention guard's budget, the crash device's shape. */
    @Test
    fun `retention budget is heap-bound on the 256MB crash device`() {
        // Moto G55 shape: 256MB heap, plenty of RAM: RAW min(ram/4, heap/2)
        // = 128MB; the guard divides by PCM_PEAK_COPIES at ITS site
        // (42.7MB, ~11 min: the 1.13.2 crash died at ~77MB, so the
        // undivided budget would trip too late).
        assertEquals(
            128L * 1024 * 1024,
            AudioDurationPolicy.retentionBudgetBytes(2L * 1024 * 1024 * 1024, 256L * 1024 * 1024))
    }

    @Test
    fun `retention budget fail-open is the 10-minute equivalent`() {
        // Unreadable memory: the RAW 600s-equivalent seed (the guard then
        // divides by PCM_PEAK_COPIES, landing conservative - right for an
        // OOM guard under unknown memory).
        val seed = AudioDurationPolicy.VAD_MIN_SECONDS * AudioDurationPolicy.PCM_BYTES_PER_SECOND
        assertEquals(seed, AudioDurationPolicy.retentionBudgetBytes(null, null))
        // The full fail-open matrix.
        assertEquals(seed, AudioDurationPolicy.retentionBudgetBytes(0L, 256L * 1024 * 1024))
        assertEquals(seed, AudioDurationPolicy.retentionBudgetBytes(2L * 1024 * 1024 * 1024, 0L))
    }

    @Test
    fun `speaker pass goes windowed only above the whole-file ceiling`() {
        // The 256MB-heap crash device: a 42.7MB retention budget, ~11 min.
        val ceiling = AudioDurationPolicy.ceilingSeconds(
            AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM, 2L * 1024 * 1024 * 1024, 256L * 1024 * 1024)
        val twoHours = 2 * 3600.0
        assertEquals(AudioDurationPolicy.SpeakerPass.WINDOWED,
            AudioDurationPolicy.speakerPass(twoHours, ceiling))
        assertEquals(AudioDurationPolicy.SpeakerPass.WHOLE_FILE,
            AudioDurationPolicy.speakerPass(ceiling.toDouble(), ceiling))
        assertEquals(AudioDurationPolicy.SpeakerPass.WINDOWED,
            AudioDurationPolicy.speakerPass(ceiling + 0.5, ceiling))
        assertEquals(AudioDurationPolicy.SpeakerPass.WHOLE_FILE,
            AudioDurationPolicy.speakerPass(60.0, ceiling))
    }

    @Test
    fun `an unreadable duration keeps the whole-file speaker pass`() {
        // The TASK-728 runtime guard covers these: it measures what is retained.
        assertEquals(AudioDurationPolicy.SpeakerPass.WHOLE_FILE,
            AudioDurationPolicy.speakerPass(null, AudioDurationPolicy.VAD_MIN_SECONDS))
        assertEquals(AudioDurationPolicy.SpeakerPass.WHOLE_FILE,
            AudioDurationPolicy.speakerPass(0.0, AudioDurationPolicy.VAD_MIN_SECONDS))
        assertEquals(AudioDurationPolicy.SpeakerPass.WHOLE_FILE,
            AudioDurationPolicy.speakerPass(-1.0, AudioDurationPolicy.VAD_MIN_SECONDS))
    }
}
