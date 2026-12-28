package com.antivocale.app.transcription

import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.testing.mockStrContext
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * TASK-1313: the initialize lane must not fold a CancellationException into
 * Result.failure(ModelLoadError). Two CE classes reach the load's catch:
 * an EXTERNAL cancel (the caller's job cancelled mid-load) and an INNER
 * cancellation surfacing at the dictionary read while the caller's job is
 * still alive (a child scope or timeout aborting upstream). The external
 * class already propagates today through withContext's exit check (pinned
 * here so a future restructuring cannot lose it silently); the inner class
 * is what the generic catch(Exception) folds today, turning a cancellation
 * into a BACKEND_LOAD_FAILED row. The decode lanes' folds carry the same
 * alignment through the shared [decodeResultCatching] seam (see
 * DecodeResultFoldTest); their bodies need live native recognizers, which
 * the JVM cannot construct (the AAR classes' static init loads the JNI
 * library), so their wiring is device territory.
 */
class SherpaBackendCancellationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var preferences: com.antivocale.app.data.PreferencesManager

    @Before
    fun setUp() {
        seedCatalogForTest()
        preferences = mockk(relaxed = true)
    }

    /** Load-ready fake: a dir the load gates pass without pin hashing. */
    private fun loadableWhisperDir(): File {
        val entry = BundledCatalog.byId(BuiltInBackendIds.WHISPER)!!
        val variant = entry.defaultVariant
        // A dir name that matches no variant dirName: variantForDirName falls
        // back to the default variant and variantMatchesDir is false, so the
        // load gate hashes NOTHING (empty pin sets) and only the structural
        // checks run. Whisper skips the ONNX metadata scan by catalog flag.
        val dir = File(tmp.newFolder("load-cancel-parent"), "not-a-catalog-variant")
        dir.mkdirs()
        variant.files.forEach { f ->
            val file = File(dir, f.name)
            if (f.name.endsWith(".onnx")) {
                file.writeBytes(ByteArray(2048).also { it[0] = 0x08 })
            } else {
                file.writeText((1..100).joinToString("\n") { "tok$it $it" })
            }
        }
        return dir
    }

    private fun loadConfig() = BackendConfig.SherpaOnnxConfig(
        modelDir = loadableWhisperDir().absolutePath,
        modelType = "whisper",
        numThreads = 4)

    /**
     * EXTERNAL cancel (the pin): the caller's job cancelled while the load
     * parks at the dictionary read. withContext's exit rethrows the
     * cancellation even when the inner catch folded the CE, so the cancelled
     * caller is never answered. Green before AND after TASK-1313: this pins
     * the boundary contract the fix must not regress.
     */
    @Test
    fun `an external caller cancel mid-load propagates, never answers`() = runBlocking {
        val reached = CompletableDeferred<Unit>()
        every { preferences.keywordBiasing } returns flow {
            reached.complete(Unit)
            awaitCancellation()
        }
        val backend = SherpaBackend(BuiltInBackendIds.WHISPER, preferences)

        val probe = CancelProbe()
        launchCancelProbe(probe) {
            backend.initialize(mockStrContext(tmp.newFolder()), loadConfig())
        }
        withTimeout(10_000) { reached.await() }
        probe.job.cancelAndJoin()

        assertFalse("a cancelled caller must not be answered", probe.answered.get())
        assertTrue("the cancelled load job must end cancelled", probe.job.isCancelled)
        assertTrue("the surfacing exception must be the cancellation",
            probe.completion.get() is CancellationException)
    }

    /**
     * INNER cancellation (the TASK-1313 fix): the dictionary read's upstream
     * aborts with a CancellationException while the caller's job is alive
     * (child scope or timeout shaped; no withContext exit rethrow saves it).
     * Today catch(Exception) folds it into ModelLoadError and the load
     * ANSWERS a cancellation with a failure; the rethrow arm must propagate
     * it so the orchestrator's cancellation arms, not its failure arms, own
     * the outcome.
     */
    @Test
    fun `an inner cancellation at the dictionary read propagates instead of folding into ModelLoadError`() = runBlocking {
        every { preferences.keywordBiasing } returns flow {
            throw CancellationException("child scope cancelled upstream")
        }
        val backend = SherpaBackend(BuiltInBackendIds.WHISPER, preferences)

        val probe = CancelProbe()
        launchCancelProbe(probe) {
            backend.initialize(mockStrContext(tmp.newFolder()), loadConfig())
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

/**
 * TASK-1313 (/simplify): the ONE scaffolding behind the repo's
 * cancellation-propagation tests (the transcription suites here plus the
 * benchmark suite's BenchmarkManagerCancellationTest). [launchCancelProbe]
 * runs [block] on Unconfined, records whether the engine ever ANSWERED (the
 * block returned normally) and the job's completion cause; the caller
 * cancels/joins and asserts its own contract. The assertions stay at the
 * call sites because each test names a different one (isCancelled, the CE
 * type, resource verifies, orchestrator writeback checks).
 */
internal class CancelProbe {
    lateinit var job: Job
    val answered = AtomicBoolean(false)
    val completion = AtomicReference<Throwable?>()
}

internal fun CoroutineScope.launchCancelProbe(
    probe: CancelProbe,
    block: suspend CoroutineScope.() -> Unit,
): Job {
    val job = launch(Dispatchers.Unconfined) {
        block()
        probe.answered.set(true)
    }
    probe.job = job
    job.invokeOnCompletion { probe.completion.set(it) }
    return job
}
