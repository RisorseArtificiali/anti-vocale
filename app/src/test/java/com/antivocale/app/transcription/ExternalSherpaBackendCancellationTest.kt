package com.antivocale.app.transcription

import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelSource
import com.antivocale.app.data.FilePin
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.data.PreferencesManager
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * TASK-1313: the external engine's initialize lane must not fold a
 * CancellationException into Result.failure(ModelLoadError). The dictionary
 * read inside the load's try is a real suspension point; an inner
 * cancellation (child scope or timeout shaped, while the caller's job is
 * alive) surfaced there today as a ModelLoadError answer, and the
 * orchestrator's BACKEND_LOAD_FAILED arm wrote an error row for it. The
 * record and dir pass every pre-native gate for real (roles present, the
 * parakeet fixture carries the transducer metadata keys, the record's pins
 * are the actual shas of the bytes on disk), so the load reaches the
 * dictionary read exactly as a healthy import does.
 */
class ExternalSherpaBackendCancellationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val preferences = mockk<PreferencesManager>(relaxed = true)

    /**
     * A TRANSDUCER record whose dir passes the whole pre-native chain. The
     * encoder is the parakeet stock tail fixture (all metadata props, no
     * chunk_shift: an offline NeMo export) prepended with a structural ONNX
     * head, because the fixture alone starts with tail bytes and would fail
     * the first-byte magic check; the other roles are minimal valid-shaped
     * files. The record's pins are the REAL shas so the integrity gate
     * passes without any heal.
     */
    private fun recordPassingGates(): ExternalModelRecord {
        val dir = File(tmp.newFolder("ext-cancel"), "model")
        dir.mkdirs()
        val fixture = javaClass.classLoader!!.getResource("parakeet_stock_tail.bin")
            ?.readBytes()
            ?: throw IllegalStateException("Test fixture not found: parakeet_stock_tail.bin")
        fun fakeOnnx(): ByteArray = ByteArray(2048).also { it[0] = 0x08 }
        val encoder = fakeOnnx() + fixture
        val decoder = fakeOnnx()
        val joiner = fakeOnnx()
        val tokens = (1..100).joinToString("\n") { "tok$it $it" }.toByteArray()
        File(dir, SherpaBackend.CANONICAL_ENCODER).writeBytes(encoder)
        File(dir, SherpaBackend.CANONICAL_DECODER).writeBytes(decoder)
        File(dir, SherpaBackend.CANONICAL_JOINER).writeBytes(joiner)
        File(dir, SherpaBackend.CANONICAL_TOKENS).writeBytes(tokens)
        return ExternalModelRecord(
            id = "cancelprobe01",
            displayName = "Cancel probe model",
            dir = dir.absolutePath,
            family = ModelFamily.TRANSDUCER,
            modelType = "nemo_transducer",
            languages = listOf("en"),
            source = ExternalModelSource.LOCAL,
            sourceUrl = null,
            files = mapOf(
                SherpaBackend.CANONICAL_ENCODER to FilePin(sha256ForTest(encoder), verified = true),
                SherpaBackend.CANONICAL_DECODER to FilePin(sha256ForTest(decoder), verified = true),
                SherpaBackend.CANONICAL_JOINER to FilePin(sha256ForTest(joiner), verified = true),
                SherpaBackend.CANONICAL_TOKENS to FilePin(sha256ForTest(tokens), verified = true)),
            sizeBytes = 1L,
            importedAt = 0L,
        )
    }

    @Test
    fun `an inner cancellation at the dictionary read propagates instead of folding into ModelLoadError`() = runBlocking {
        every { preferences.keywordBiasing } returns flow {
            throw CancellationException("child scope cancelled upstream")
        }
        val backend = ExternalSherpaBackend(preferences)
        val record = recordPassingGates()

        val probe = CancelProbe()
        launchCancelProbe(probe) {
            backend.initialize(
                mockk(relaxed = true),
                BackendConfig.ExternalConfig(record, numThreads = 4, provider = "cpu"))
        }
        probe.job.join()

        assertFalse("the load must not answer an inner cancellation with a failure",
            probe.answered.get())
        val cause = probe.completion.get()
        assertNotNull("the job must complete with the cancellation, not return", cause)
        assertTrue("expected the CancellationException to propagate, got: $cause",
            cause is CancellationException)
    }
}
