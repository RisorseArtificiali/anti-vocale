package com.antivocale.app.transcription

import com.antivocale.app.data.catalog.BundledCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-364 drift guard: the audio-limit display fact (GH #49) moved from
 * ModelInfoProvider's Kotlin map into the catalog (`flags.maxAudioDurationSeconds`).
 * Pins the migration from two sides: the AudioLimit derived for the model list
 * is unchanged (display parity), and ModelInfoProvider does not reintroduce
 * caps for catalog-backed models (it remains the source only for the non-catalog
 * Gemma variants). Per-entry flag values are pinned by BundledModelCatalogTest.
 */
class ModelAudioLimitCatalogTest {

    /**
     * Expected label per catalog entry id. FORCING FUNCTION, deliberate: every
     * FUTURE catalog entry fails this map until it consciously declares its
     * expected audio-limit label here, so a capped model can never silently
     * fall back to NoKnownLimit (TASK-364's worst case).
     */
    private val expectedLabels = mapOf(
        "sherpa-onnx" to AudioLimit.ChunkedAnyLength, // 60s chunks (TASK-406)
        "whisper" to AudioLimit.ChunkedAnyLength, // 30s cap + 29s chunks (TASK-718: under sherpa's 29.5s decode cap)
        "qwen3-asr" to AudioLimit.ChunkedAnyLength, // 30s cap + 30s chunks (its own native cap)
        "nemotron-streaming" to AudioLimit.ChunkedAnyLength, // streaming; TASK-1118 fix: the chunk cap routes it through the pipelined arm
        "gigaam" to AudioLimit.ChunkedAnyLength, // 30s chunks (TASK-448: quality degrades from ~60s, collapses by ~90s per pass)
        // TASK-853: whole-clip (the engine windows past 30s internally), no
        // declared cap: NoKnownLimit.
        "whistle" to AudioLimit.NoKnownLimit,
        // TASK-1409: the same shape (own sliding window, whole clip, no
        // declared cap; the whole-file PCM memory ceiling applies as for
        // whistle).
        "tinyasr" to AudioLimit.NoKnownLimit,
        // TASK-1161: the Cohere speech2text lane takes the whole clip (the
        // runner windows 30s internally, the whistle shape): NoKnownLimit.
        "cohere-transcribe" to AudioLimit.NoKnownLimit,
        // TASK-1059 (GH #190): the LLM chunks at 30s, but Gemma's FORCED
        // VAD-aligned segmentation pins every run to the whole-file PCM path
        // (memory ceiling); the 4h streaming valve the old ChunkedAnyLength
        // label promised is unreachable (the S24 Ultra 57-minute failure).
        "llm" to AudioLimit.ChunkedMemoryCapped,
    )

    @Test
    fun `the llm backend exposes the chunk size the label derives from`() {
        // Moved from ModelAudioLimitLlmCoherenceTest (its subject became the
        // catalog pin above; this backend fact stays). TASK-1164 2g: the
        // property widened to Int? (null on the OMNI_RUNNER lane), so the
        // assertEquals pins the engine lane's value AND its non-nullness;
        // the old `> 0` belt no longer compiles on the nullable type and
        // added nothing the equality did not.
        val backend = LlmTranscriptionBackend(io.mockk.mockk(relaxed = true))
        assertEquals(LlmTranscriptionBackend.AUDIO_CHUNK_SECONDS, backend.maxChunkDurationSeconds)
        // The removed `> 0` belt guarded the CONSTANT's positivity, not the
        // type: assertEquals passes whenever the property equals the
        // constant, whatever the constant's sign (code-review 2g F5).
        assertTrue(LlmTranscriptionBackend.AUDIO_CHUNK_SECONDS > 0)
    }

    /**
     * TASK-1059: the catalog flag is a display MIRROR of the backend rule
     * ([LlmTranscriptionBackend.requiresVadAlignedChunkingFor], filename-gated).
     * For every declared llm variant the flag must equal the rule evaluated on
     * that variant's file name: a VibeVoice-named variant added to the catalog
     * flips the rule to false (it CAN stream when VAD is off), so this pin
     * forces a conscious entry-level decision on the label instead of a silent
     * drift toward a label one of the variants cannot honor.
     */
    @Test
    fun `the llm forced-VAD flag mirrors the backend rule for every declared variant`() {
        val llmEntry = catalog().first { it.id == LlmTranscriptionBackend.BACKEND_ID }
        assertTrue("the pin below is meaningless without the flag", llmEntry.flags.forcesVadAlignedChunking)
        for (variant in llmEntry.variants) {
            // The runtime rule reads the SELECTED model path, not the whole
            // file list: evaluate the primary .litertlm file so an auxiliary
            // asset name cannot flip the pin.
            val primary = variant.files.firstOrNull { it.name.endsWith(".litertlm") }?.name
                ?: variant.files.joinToString("/") { it.name }
            assertEquals(
                "variant '${variant.name}' disagrees with the backend rule",
                llmEntry.flags.forcesVadAlignedChunking,
                LlmTranscriptionBackend.requiresVadAlignedChunkingFor(primary),
            )
        }
    }

    @Test
    fun `model-list audio limit is unchanged for every entry`() {
        for (entry in catalog()) {
            assertEquals(
                "entry ${entry.id} must keep its pre-TASK-364 label",
                expectedLabels.getValue(entry.id),
                audioLimitForCatalogEntry(entry),
            )
        }
    }

    @Test
    fun `model info no longer carries caps for catalog models`() {
        for (entry in catalog()) {
            for (variant in entry.variants) {
                val info = ModelInfoProvider.getInfoByDirName(variant.dirName)
                assertTrue("variant '${variant.dirName}' must still resolve to ModelInfo", info != null)
                assertNull(
                    "catalog variant '${variant.dirName}' must take its cap from the catalog flag, not ModelInfoProvider",
                    info?.maxAudioDuration,
                )
            }
        }
    }

    private fun catalog(): List<com.antivocale.app.data.catalog.CatalogEntry> {
        seedCatalogForTest()
        return BundledCatalog.entries()
    }
}
