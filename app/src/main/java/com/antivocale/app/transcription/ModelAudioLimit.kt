package com.antivocale.app.transcription

import com.antivocale.app.data.catalog.CatalogEntry

/**
 * GH #49: a model's audio-length capability, derived from metadata only so the
 * model selection UI can declare it BEFORE the download (no per-model UI
 * strings). Terminology mirrors FAQ.md: the per-segment limit is the model's
 * own; anything beyond it is software chunking.
 */
sealed interface AudioLimit {
    /** The model accepts at most [seconds] of audio in one pass (e.g. Gemma: 30s). */
    data class HardCap(val seconds: Int) : AudioLimit

    /** No per-segment limit: longer inputs are chunked in software and
     *  concatenated, and the streaming path they take refuses no duration
     *  (TASK-1122 increment 4, GH #190). */
    data object ChunkedAnyLength : AudioLimit

    /**
     * TASK-1059 (GH #190): chunked in software, but the backend FORCES
     * VAD-aligned segmentation, so every run decodes the whole file into PCM
     * ([AudioDurationPolicy.decodePathFor] with vadEnabled=true). The
     * streaming path, and the no-length-limit it advertises (TASK-1122
     * increment 4), is unreachable; the practical ceiling is the
     * device-memory-derived one. Gemma is the shipped instance (TASK-370:
     * mid-word cuts garble its chunks, so the alignment cannot be turned
     * off at the model level).
     */
    data object ChunkedMemoryCapped : AudioLimit

    /** No known limit (offline transducers without a cap, streaming models). */
    data object NoKnownLimit : AudioLimit
}

/**
 * @param maxAudioDuration hard per-pass cap (null = none)
 * @param chunkDurationSeconds chunk size; > 0 means the app chunks inputs at
 *   that size, i.e. any length is accepted
 * @param forcesVadAlignedChunking the backend forces VAD-aligned segmentation
 *   regardless of the user toggle ([TranscriptionBackend.requiresVadAlignedChunking]
 *   is the runtime source; the catalog flag mirrors it). With chunking + forced
 *   alignment the decode path is always whole-file PCM, so the streaming path
 *   can never be taken and the label must not promise its no-length-limit.
 */
fun audioLimit(
    maxAudioDuration: Int?,
    chunkDurationSeconds: Int,
    forcesVadAlignedChunking: Boolean = false,
): AudioLimit =
    when {
        // Chunking wins: Whisper/Qwen3 declare BOTH a 30s maxAudioDuration and
        // 30s chunks; with software chunking any length is accepted, so their
        // per-segment cap is an implementation detail, not a user-facing limit.
        chunkDurationSeconds > 0 && !forcesVadAlignedChunking -> AudioLimit.ChunkedAnyLength
        // TASK-1059: same chunking, but the forced alignment pins the decode
        // to whole-file PCM under the memory ceiling (Gemma).
        chunkDurationSeconds > 0 -> AudioLimit.ChunkedMemoryCapped
        maxAudioDuration != null -> AudioLimit.HardCap(maxAudioDuration)
        else -> AudioLimit.NoKnownLimit
    }

/**
 * Single derivation points so every UI surface resolves the limit the same way
 * (GH #49). Catalog entries carry BOTH facts in their flags (the cap as
 * maxAudioDurationSeconds, the chunk size as chunkDurationSeconds); the
 * non-catalog Gemma variants keep their cap in ModelInfoProvider directly.
 */
fun audioLimitForCatalogEntry(entry: CatalogEntry): AudioLimit =
    audioLimit(
        maxAudioDuration = entry.flags.maxAudioDurationSeconds.takeIf { it > 0 },
        chunkDurationSeconds = entry.flags.chunkDurationSeconds,
        forcesVadAlignedChunking = entry.flags.forcesVadAlignedChunking,
    )

fun audioLimitForVariants(
    variants: List<ModelVariant>,
    chunkDurationSeconds: Int = 0,
    forcesVadAlignedChunking: Boolean = false,
): AudioLimit =
    audioLimit(
        maxAudioDuration = variants.firstNotNullOfOrNull { ModelInfoProvider.getInfo(it)?.maxAudioDuration },
        chunkDurationSeconds = chunkDurationSeconds,
        forcesVadAlignedChunking = forcesVadAlignedChunking,
    )
