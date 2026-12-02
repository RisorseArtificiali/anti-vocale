package com.antivocale.app.transcription

import org.junit.Assert.*
import org.junit.Test

/**
 * GH #49: the model selection UI must declare each model's audio limit BEFORE
 * download, derived from metadata only (no per-model hardcoded UI strings).
 */
class ModelAudioLimitTest {

    @Test
    fun `hard cap applies when a max duration is declared without chunking`() {
        // Gemma: 30s hard limit, no chunking
        assertEquals(AudioLimit.HardCap(30), audioLimit(maxAudioDuration = 30, chunkDurationSeconds = 0))
    }

    @Test
    fun `chunking wins over the per-segment cap`() {
        // Whisper/Qwen3 declare maxAudioDuration=30 with chunks at/below it
        // (whisper 29 since TASK-718, qwen3 30): with
        // software chunking any length is accepted, so the cap is not user-facing
        assertEquals(AudioLimit.ChunkedAnyLength, audioLimit(maxAudioDuration = 30, chunkDurationSeconds = 30))
    }

    @Test
    fun `chunked models are any-length`() {
        // Parakeet (60s chunks since TASK-406; the model's own attention cap is 400s)
        assertEquals(AudioLimit.ChunkedAnyLength, audioLimit(null, 60))
    }

    @Test
    fun `models without limits report no known limit`() {
        // GigaAM (offline transducer, no cap), Nemotron (streaming)
        assertEquals(AudioLimit.NoKnownLimit, audioLimit(null, 0))
    }

    /**
     * TASK-1059 (GH #190): forced VAD alignment pins the decode path to
     * whole-file PCM even though the backend declares a chunk size, so the
     * streaming valve and its hours are unreachable. Gemma (llm backend,
     * TASK-370): the 4h ChunkedAnyLength label promised a path the orchestrator
     * can never take (the S24 Ultra 57-minute failure).
     */
    @Test
    fun `forced VAD alignment turns the chunked claim into the memory-capped form`() {
        // Gemma: AUDIO_CHUNK_SECONDS=30 but requiresVadAlignedChunkingFor(gemma path)=true
        assertEquals(
            AudioLimit.ChunkedMemoryCapped,
            audioLimit(maxAudioDuration = null, chunkDurationSeconds = 30, forcesVadAlignedChunking = true),
        )
    }

    @Test
    fun `a genuinely chunked backend keeps ChunkedAnyLength regardless of the flag default`() {
        // Whisper-class: not forced, the flag default keeps the old derivation
        assertEquals(AudioLimit.ChunkedAnyLength, audioLimit(maxAudioDuration = 30, chunkDurationSeconds = 29))
    }

    /**
     * TASK-1036 null-chunk arm stays covered: a backend without a chunk cap
     * (Whistle) never streams either, but through the null-chunk arm, not the
     * forced-VAD one, so it keeps NoKnownLimit (whose label already states
     * "device memory otherwise").
     */
    @Test
    fun `the null-chunk whole-file arm stays NoKnownLimit`() {
        // Whistle: no chunk cap, no maxAudioDuration, forced-VAD false
        assertEquals(AudioLimit.NoKnownLimit, audioLimit(null, 0, forcesVadAlignedChunking = false))
    }
}
