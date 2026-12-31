package com.antivocale.app.transcription

import com.antivocale.app.R
import com.antivocale.app.data.catalog.PlaceholderSlot

enum class ArchitectureType {
    ENCODER_DECODER,
    TRANSDUCER,
    ENCODER_ONLY_CTC,
    LLM
}

data class ModelInfo(
    val architectureType: ArchitectureType,
    /**
     * Hard per-pass audio cap (GH #49 display fact). Catalog-backed models carry
     * it in `models_catalog.json` (`flags.maxAudioDurationSeconds`); only the
     * non-catalog Gemma variants set it here. null = no known limit.
     */
    val maxAudioDuration: Int? = null,
    val recommendedThreads: IntRange,
    val quantizationLevel: String?,
    val isArm64Only: Boolean,
    val supportsProgressiveTranscription: Boolean,
    val vadRecommended: Boolean,
    val benchmarkWer: Float?,
    val relativeSpeed: String?,
    val bestFor: Int,
    /**
     * TASK-947: the format slots the [bestFor] claim declares (see
     * PlaceholderSlot), empty by default. The values never live here: the
     * overlay maps them onto the variant's OWN size and language-count
     * truth through the shared slot mapping, so a repinned catalog cannot
     * drift from the claim text.
     */
    val bestForPlaceholders: List<PlaceholderSlot> = emptyList(),
    val performanceNotes: Int,
)

object ModelInfoProvider {

    /** TASK-1409 B1: the ONE info row every tinyasr pack dirName shares. */
    private val tinyasrInfo: ModelInfo by lazy {
        ModelInfo(
            architectureType = ArchitectureType.ENCODER_DECODER,
            recommendedThreads = 2..4,
            quantizationLevel = "INT4",
            isArm64Only = false,
            supportsProgressiveTranscription = false,
            vadRecommended = false,
            benchmarkWer = null,
            relativeSpeed = null,
            bestFor = R.string.model_info_best_for_tinyasr,
            bestForPlaceholders = listOf(PlaceholderSlot.SIZE),
            performanceNotes = R.string.model_info_notes_tinyasr
        )
    }

    private val infoMap: Map<String, ModelInfo> by lazy {
        // Shared across the storage-dir and the catalog variant dir-names.
        val parakeetInfo = ModelInfo(
            architectureType = ArchitectureType.TRANSDUCER,
            recommendedThreads = 6..8,
            quantizationLevel = "INT8",
            isArm64Only = true,
            supportsProgressiveTranscription = false,
            vadRecommended = false,
            benchmarkWer = 5.4f,
            relativeSpeed = "17.6x",
            bestFor = R.string.model_info_best_for_parakeet,
            performanceNotes = R.string.model_info_notes_parakeet
        )
        val nemotronInfo = ModelInfo(
            architectureType = ArchitectureType.TRANSDUCER,
            recommendedThreads = 4..6,
            quantizationLevel = "INT8",
            isArm64Only = true,
            supportsProgressiveTranscription = true,
            vadRecommended = false,
            benchmarkWer = null,
            relativeSpeed = null,
            bestFor = R.string.model_info_best_for_nemotron,
            performanceNotes = R.string.model_info_notes_nemotron
        )

        buildMap {
            put("sherpa-onnx-whisper-small", ModelInfo(
                architectureType = ArchitectureType.ENCODER_DECODER,
                recommendedThreads = 2..4,
                quantizationLevel = null,
                isArm64Only = false,
                supportsProgressiveTranscription = true,
                vadRecommended = true,
                benchmarkWer = null,
                relativeSpeed = null,
                bestFor = R.string.model_info_best_for_whisper_small,
                performanceNotes = R.string.model_info_notes_whisper_small
            ))

            put("sherpa-onnx-whisper-turbo", ModelInfo(
                architectureType = ArchitectureType.ENCODER_DECODER,
                recommendedThreads = 4..6,
                quantizationLevel = null,
                isArm64Only = false,
                supportsProgressiveTranscription = true,
                vadRecommended = true,
                benchmarkWer = 6.3f,
                relativeSpeed = "3x",
                bestFor = R.string.model_info_best_for_whisper_turbo,
                performanceNotes = R.string.model_info_notes_whisper_turbo
            ))

            put("sherpa-onnx-whisper-medium", ModelInfo(
                architectureType = ArchitectureType.ENCODER_DECODER,
                recommendedThreads = 4..6,
                quantizationLevel = null,
                isArm64Only = false,
                supportsProgressiveTranscription = true,
                vadRecommended = true,
                benchmarkWer = null,
                relativeSpeed = null,
                bestFor = R.string.model_info_best_for_whisper_medium,
                performanceNotes = R.string.model_info_notes_whisper_medium
            ))

            put("sherpa-onnx-whisper-distil-large-v3-it", ModelInfo(
                architectureType = ArchitectureType.ENCODER_DECODER,
                recommendedThreads = 4..6,
                quantizationLevel = "INT8",
                isArm64Only = false,
                supportsProgressiveTranscription = true,
                vadRecommended = true,
                benchmarkWer = 4.3f,
                relativeSpeed = "1x (Baseline)",
                bestFor = R.string.model_info_best_for_distil_it,
                performanceNotes = R.string.model_info_notes_distil_it
            ))

            put("sherpa-onnx-qwen3-asr-0.6b-int4", ModelInfo(
                architectureType = ArchitectureType.ENCODER_ONLY_CTC,
                recommendedThreads = 4..6,
                quantizationLevel = "INT4",
                isArm64Only = true,
                supportsProgressiveTranscription = false,
                vadRecommended = true,
                benchmarkWer = 12.2f,
                relativeSpeed = null,
                bestFor = R.string.model_info_best_for_qwen3,
                bestForPlaceholders = listOf(PlaceholderSlot.COUNT),
                performanceNotes = R.string.model_info_notes_qwen3
            ))

            // Both variant dir-names resolve to the same per-model info, so the
            // section-level overlay and the per-variant cards share it. (The catalog
            // storage dir "parakeet-tdt" is NOT a key: since TASK-364 no production
            // lookup keys by storage dir.)
            put("parakeet-tdt-0.6b-v3-smoothquant", parakeetInfo)
            put("parakeet-tdt-0.6b-v3-int8", parakeetInfo)

            // Nemotron single-variant: key is the catalog variant dir-name.
            put("nemotron-3.5-asr-streaming-0.6b-1120ms-int8", nemotronInfo)

            // TASK-1155: both GigaAM variant dir-names share the per-model info
            // (v3 stays as the non-default compat variant of the 1.18.1 slot
            // swap so an existing v3 install keeps validating and loading).
            val gigaamInfo = ModelInfo(
                architectureType = ArchitectureType.TRANSDUCER,
                recommendedThreads = 4..6,
                quantizationLevel = "INT8",
                isArm64Only = true,
                supportsProgressiveTranscription = false,
                vadRecommended = false,
                benchmarkWer = null,
                relativeSpeed = null,
                bestFor = R.string.model_info_best_for_gigaam,
                performanceNotes = R.string.model_info_notes_gigaam
            )
            put("gigaam-v4", gigaamInfo)
            put("gigaam-v3", gigaamInfo)

            // TASK-853: the Cactus Whistle engine (single .cact file).
            put("whistle-v1", ModelInfo(
                architectureType = ArchitectureType.ENCODER_DECODER,
                recommendedThreads = 1..4,
                quantizationLevel = "INT8",
                isArm64Only = true,
                supportsProgressiveTranscription = false,
                vadRecommended = false,
                benchmarkWer = null,
                relativeSpeed = null,
                bestFor = R.string.model_info_best_for_whistle,
                bestForPlaceholders = listOf(PlaceholderSlot.SIZE, PlaceholderSlot.COUNT),
                performanceNotes = R.string.model_info_notes_whistle
            ))

            // TASK-1161: the Cohere speech2text exec lane. All fourteen
            // per-language variants share one info row: the bundles differ
            // only in the pinned decoder prompt. arm64-only because the
            // omni_runner binary ships as an arm64-v8a native library.
            val cohereInfo = ModelInfo(
                architectureType = ArchitectureType.ENCODER_DECODER,
                recommendedThreads = 4..6,
                quantizationLevel = "INT8",
                isArm64Only = true,
                supportsProgressiveTranscription = false,
                vadRecommended = false,
                benchmarkWer = null,
                relativeSpeed = null,
                bestFor = R.string.model_info_best_for_cohere_transcribe,
                bestForPlaceholders = listOf(PlaceholderSlot.SIZE),
                performanceNotes = R.string.model_info_notes_cohere
            )
            for (lang in listOf("en", "it", "de", "es", "fr", "nl", "pl", "pt", "el", "ar", "zh", "ja", "ko", "vi")) {
                put("cohere-transcribe-nano-$lang", cohereInfo)
            }

            // Shared base for every Gemma variant. TASK-365: the audio cap
            // moved to the catalog flag (chunkDurationSeconds 30: the LLM
            // chunks and concatenates, the label says any-length-split);
            // per-variant entries override threads/quant.
            val gemmaInfoBase = ModelInfo(
                architectureType = ArchitectureType.LLM,
                maxAudioDuration = null,
                recommendedThreads = 4..6,
                quantizationLevel = null,
                isArm64Only = false,
                supportsProgressiveTranscription = false,
                vadRecommended = false,
                benchmarkWer = null,
                relativeSpeed = null,
                bestFor = R.string.model_info_best_for_gemma,
                performanceNotes = R.string.model_info_notes_gemma
            )

            put("gemma-4-e2b", gemmaInfoBase.copy())

            put("gemma-4-e4b", gemmaInfoBase.copy(
                recommendedThreads = 6..8))
        }
    }

    fun getInfo(variant: ModelVariant): ModelInfo? = infoForDirName(variant.dirName)

    /**
     * String-keyed seam for the catalog-parity tests: they pin that every
     * catalog variant dir-name resolves here. Production resolves through
     * [getInfo] (the ModelVariant enum); no production caller keys by raw
     * string since TASK-364 moved the audio-limit join onto catalog flags.
     */
    @androidx.annotation.VisibleForTesting
    fun getInfoByDirName(dirName: String): ModelInfo? = infoForDirName(dirName)

    private fun infoForDirName(dirName: String): ModelInfo? =
        infoMap[dirName] ?: tinyasrInfoFor(dirName)

    /**
     * TASK-1409 B1: every tinyasr PACK dirName (38 of them, the storageDir
     * prefix) shares ONE info row, resolved by prefix instead of 38 map
     * rows (the Cohere shared-row precedent).
     */
    private fun tinyasrInfoFor(dirName: String): ModelInfo? =
        if (dirName.startsWith("tinyasr-")) tinyasrInfo else null
}
