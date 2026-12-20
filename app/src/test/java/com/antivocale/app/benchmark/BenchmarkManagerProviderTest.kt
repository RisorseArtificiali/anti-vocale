package com.antivocale.app.benchmark

import android.content.Context
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.transcription.BackendConfig
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.transcription.InferenceProvider
import com.antivocale.app.transcription.TranscriptionBackend
import com.antivocale.app.transcription.TranscriptionResult
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.spyk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1178 finding 3: the persisted provider row must name the engine that
 * actually ran. A sherpa run persists the config's provider; an exec-lane
 * (LiteRTConfig) run persists the provider the runner itself runs with (the
 * executor hardcodes cpu) instead of an empty string. The Cohere card's
 * cached result row was blank before. The review round added the external
 * lane: an ExternalConfig carries the resolved provider the external engine
 * actually applies, and it must persist too.
 */
class BenchmarkManagerProviderTest {

    private val context = mockk<Context>(relaxed = true)
    private val preferencesManager = mockk<PreferencesManager>(relaxed = true)
    // Same registry-spy shape as BenchmarkManagerResidencyTest: name
    // resolution falls back to the raw displayName.
    private val backendRegistry = spyk(BackendRegistry(mockk(relaxed = true), mockk(relaxed = true))) {
        every { byBackendId(any()) } returns null
    }

    private fun backend(): TranscriptionBackend = mockk(relaxed = true) {
        every { id } returns "llm"
        every { displayName } returns "Cohere"
        coEvery { transcribeAudio(any(), any(), any()) } returns
            Result.success(TranscriptionResult(text = ""))
    }

    private suspend fun persistedProvider(config: BackendConfig): String? {
        val json = slot<String>()
        coEvery { preferencesManager.saveBenchmarkResult(any(), capture(json)) } just runs
        val manager = BenchmarkManager(context, preferencesManager, backendRegistry)
        val result = manager.runBenchmark(backend(), config)
        assertTrue(result.isSuccess)
        return BenchmarkResult.fromJson(json.captured)?.provider
    }

    @Test
    fun `exec-lane run persists the runner's cpu provider`() = runTest {
        assertEquals(
            InferenceProvider.CPU,
            persistedProvider(BackendConfig.LiteRTConfig(modelPath = "/m/cohere.litertlm")))
    }

    @Test
    fun `sherpa run persists the config provider`() = runTest {
        assertEquals(
            "nnapi",
            persistedProvider(BackendConfig.SherpaOnnxConfig(
                modelDir = "/m/whisper-b", numThreads = 4, provider = "nnapi")))
    }

    @Test
    fun `external run persists the resolved external provider`() = runTest {
        assertEquals(
            "nnapi",
            persistedProvider(BackendConfig.ExternalConfig(
                record = com.antivocale.app.ui.viewmodel.sampleRecord(),
                numThreads = 4,
                provider = "nnapi")))
    }
}
