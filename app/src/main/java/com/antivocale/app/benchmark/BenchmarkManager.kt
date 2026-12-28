package com.antivocale.app.benchmark

import android.content.Context
import android.os.Debug
import android.util.Log
import com.antivocale.app.R
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.transcription.BackendConfig
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.transcription.InferenceProvider
import com.antivocale.app.transcription.TranscriptionBackend
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Result of a model benchmark run.
 */
data class BenchmarkResult(
    val modelId: String,
    val inferenceTimeMs: Long,
    val audioDurationSeconds: Float,
    val peakMemoryMb: Float,
    val timestamp: Long = System.currentTimeMillis(),
    val provider: String = ""
) {
    /** Seconds of processing time per minute of audio (extrapolated). */
    val secondsPerMinute: Float
        get() = if (audioDurationSeconds > 0f) (inferenceTimeMs / 1000f) * (60f / audioDurationSeconds) else 0f

    /** Simple speed rating based on seconds-per-minute. */
    val rating: SpeedRating
        get() = when {
            secondsPerMinute <= 15f -> SpeedRating.FAST
            secondsPerMinute <= 30f -> SpeedRating.GOOD
            secondsPerMinute <= 60f -> SpeedRating.MODERATE
            else -> SpeedRating.SLOW
        }

    fun toJson(): String = JSONObject().apply {
        put("modelId", modelId)
        put("inferenceTimeMs", inferenceTimeMs)
        put("audioDurationSeconds", audioDurationSeconds.toDouble())
        put("peakMemoryMb", peakMemoryMb.toDouble())
        put("timestamp", timestamp)
        if (provider.isNotEmpty()) put("provider", provider)
    }.toString()

    companion object {
        fun fromJson(json: String): BenchmarkResult? = runCatching {
            val obj = JSONObject(json)
            BenchmarkResult(
                modelId = obj.getString("modelId"),
                inferenceTimeMs = obj.getLong("inferenceTimeMs"),
                audioDurationSeconds = obj.getDouble("audioDurationSeconds").toFloat(),
                peakMemoryMb = obj.getDouble("peakMemoryMb").toFloat(),
                timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                provider = obj.optString("provider", "")
            )
        }.getOrNull()
    }
}

enum class SpeedRating {
    FAST, GOOD, MODERATE, SLOW
}

/** State for a running benchmark. */
sealed class BenchmarkState {
    data object Idle : BenchmarkState()
    data class Running(val progress: Float = 0f) : BenchmarkState()
    data class Complete(val result: BenchmarkResult) : BenchmarkState()
    data class Error(val message: String) : BenchmarkState()
}

/**
 * Manages model benchmarking: runs a standardized audio sample through
 * a transcription backend and measures inference time + peak memory.
 */
@Singleton
class BenchmarkManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferencesManager: PreferencesManager,
    private val backendRegistry: BackendRegistry
) {
    companion object {
        private const val TAG = "BenchmarkManager"
        internal const val SAMPLE_DURATION_SECONDS = 10f

        /**
         * TASK-1010: the benchmark drives the shared backend directly (no
         * InferenceService), so the dictionary re-arm gate must defer here
         * too: an edit mid-benchmark must not unload under its decode.
         */
        @Volatile
        var running: Boolean = false
            internal set
    }

    private val sampleAudio: FloatArray by lazy {
        FloatArray((16000 * SAMPLE_DURATION_SECONDS).toInt())
    }

    private val sampleRate: Int = 16000

    /**
     * Run a benchmark for the given model configuration.
     * Temporarily initializes the backend, runs inference, measures time+memory, then unloads.
     *
     * Rethrows [CancellationException] instead of folding it into the failure
     * result (TASK-1313): a cancelled run settles through the caller's
     * cancellation path; the unload and running-gate finally blocks still run.
     *
     * @param resultModelId the id the result is persisted under; defaults to
     *   the backend's own id. TASK-1176: the Cohere exec lane drives the llm
     *   backend instance (a speech2text bundle routes it to the omni_runner
     *   subprocess), so the caller passes the ENTRY id to keep a Cohere run
     *   from overwriting the Gemma card's cached result key.
     */
    suspend fun runBenchmark(
        backend: TranscriptionBackend,
        config: BackendConfig,
        onProgress: (Float) -> Unit = {},
        resultModelId: String = backend.id,
    ): Result<BenchmarkResult> {
        running = true
        return try {
            onProgress(0.1f)
            // TASK-644: never benchmark a resident engine: its config is
            // whatever the last load left there (initialize also short-circuits
            // on a ready engine, so the exact config would not even apply).
            // Refuse while a native call runs on it (releasing a recognizer
            // mid-decode is a use-after-free), then unload, initialize the
            // exact config, and unload in the finally. Costs: a displaced
            // warm engine pays one extra full load here plus one on the next
            // transcription (the residency token follow-up would let the
            // matching-config case reuse the warm engine safely).
            if (backend.isBusy()) {
                return Result.failure(IllegalStateException(
                    context.getString(
                        R.string.benchmark_busy, displayNameFor(backend))))
            }
            if (backend.isReady()) {
                Log.i(TAG, "Displacing warm backend ${backend.id} for an exact-config benchmark")
                backend.unload()
            }
            Log.i(TAG, "Initializing backend ${backend.id} for benchmark")

            try {
                val initResult = backend.initialize(context, config)
                if (initResult.isFailure) {
                    return Result.failure(initResult.exceptionOrNull()
                        ?: Exception(context.getString(
                            R.string.benchmark_init_failed, displayNameFor(backend))))
                }

                onProgress(0.3f)

                val memoryBefore = getMemoryInfo()

                onProgress(0.5f)

                val startTime = System.currentTimeMillis()
                val transcriptionResult = backend.transcribeAudio(sampleAudio, sampleRate, "").map { it.text }
                val inferenceTimeMs = System.currentTimeMillis() - startTime

                onProgress(0.8f)

                if (transcriptionResult.isFailure) {
                    Log.w(TAG, "Benchmark transcription error (expected for silent audio): ${transcriptionResult.exceptionOrNull()?.message}")
                }

                val memoryAfter = getMemoryInfo()
                val peakMemoryMb = maxOf(memoryBefore, memoryAfter)

                val result = BenchmarkResult(
                    modelId = resultModelId,
                    inferenceTimeMs = inferenceTimeMs,
                    audioDurationSeconds = SAMPLE_DURATION_SECONDS,
                    peakMemoryMb = peakMemoryMb,
                    provider = when (config) {
                        is BackendConfig.SherpaOnnxConfig -> config.provider
                        // Review round (TASK-1178): external configs carry the
                        // resolved provider the external engine actually
                        // applies, so persist it like the sherpa arm.
                        is BackendConfig.ExternalConfig -> config.provider
                        // TASK-1178 finding 3: the exec-lane run persists the
                        // provider the runner itself runs with; the executor
                        // hardcodes cpu, so persisting the user's sherpa
                        // provider preference here would lie about the lane
                        // and leave the Cohere card's cached row empty.
                        is BackendConfig.LiteRTConfig -> InferenceProvider.CPU
                        else -> ""
                    }
                )

                saveResult(result)

                onProgress(1.0f)
                Log.i(TAG, "Benchmark complete for ${backend.id}: ${result.secondsPerMinute}s/min, ${peakMemoryMb}MB, rating=${result.rating}")

                Result.success(result)
            } finally {
                // TASK-644: a request may have landed on the shared engine
                // mid-benchmark (initialize short-circuits on it); unloading
                // under that decode would release the recognizer mid-flight,
                // so leave it warm and let the idle timer reclaim it.
                if (backend.isBusy()) {
                    Log.w(TAG, "Transcription arrived during the benchmark; leaving ${backend.id} warm")
                } else {
                    backend.unload()
                }
            }
        } catch (e: CancellationException) {
            // TASK-1313 (maintainer decision 2026-12-28): rethrow like the
            // engine lanes. The one caller (BenchmarkCoordinator) already
            // suppresses every write after a cancel through its cancelled()
            // guard, and cancelBenchmark writes Idle synchronously, so the
            // user state is unchanged.
            Log.i(TAG, "Benchmark cancelled")
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Benchmark failed", e)
            Result.failure(e)
        } finally {
            // TASK-1010: EVERY exit path resets the gate, including the
            // busy early-return that precedes the inner try (a stale true
            // here poisons the dictionary re-arm gate process-wide).
            running = false
        }
    }

    fun getCachedResult(modelId: String): Flow<BenchmarkResult?> {
        return preferencesManager.getBenchmarkResult(modelId).map { jsonStr ->
            jsonStr?.let { BenchmarkResult.fromJson(it) }
        }
    }

    fun getAllCachedResults(): Flow<Map<String, BenchmarkResult>> {
        return preferencesManager.getAllBenchmarkResults().map { jsonMap ->
            jsonMap.mapNotNull { (id, jsonStr) ->
                BenchmarkResult.fromJson(jsonStr)?.let { id to it }
            }.toMap()
        }
    }

    suspend fun clearCachedResult(modelId: String) {
        preferencesManager.clearBenchmarkResult(modelId)
    }

    suspend fun clearAllCachedResults() {
        preferencesManager.clearAllBenchmarkResults()
    }

    /**
     * User-visible backend name for the failure messages, resolved through
     * the registry's ONE display-name resolve
     * ([BackendRegistry.resolveDisplayName]) like every other surface
     * (TASK-955): whistle and the fixed-label families get the localized,
     * slotted name instead of the non-localized [TranscriptionBackend.displayName]
     * literal. An unregistered id or a blank derivation keeps the raw
     * displayName fallback.
     */
    private suspend fun displayNameFor(backend: TranscriptionBackend): String =
        backendRegistry.resolveDisplayName(context, preferencesManager, backend.id)
            .ifBlank { backend.displayName }

    private suspend fun saveResult(result: BenchmarkResult) {
        preferencesManager.saveBenchmarkResult(result.modelId, result.toJson())
    }

    private fun getMemoryInfo(): Float {
        val memoryInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(memoryInfo)
        return memoryInfo.totalPss / 1024f
    }
}
