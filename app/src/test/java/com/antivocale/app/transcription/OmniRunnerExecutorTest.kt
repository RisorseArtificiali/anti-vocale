package com.antivocale.app.transcription

import android.content.Context
import android.content.pm.ApplicationInfo
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * TASK-1161: the exec-lane subprocess contract. The builderFactory seam
 * substitutes the [ProcessBuilder] (and its [Process]) so no real process
 * spawns; every test pins one arm of the contract: flags, watchdog,
 * non-zero exit, empty artifact, success, and cancel reaching the OWNED
 * process handle (never a name scan).
 */
class OmniRunnerExecutorTest {

    @get:Rule val tmp = TemporaryFolder()

    private val nativeDir by lazy { tmp.newFolder("native") }
    private val cacheDir by lazy { tmp.newFolder("cache") }
    private val modelFile by lazy {
        File(tmp.newFolder("models"), "cohere-nano.litertlm").apply { writeText("model") }
    }
    private val audioFile by lazy {
        File(tmp.newFolder("audio"), "note.wav").apply { writeText("audio") }
    }

    private val context = mockk<Context>()

    @Before
    fun setUp() {
        // The runner binary must exist for every test except the
        // missing-binary one (which deletes it).
        File(nativeDir, "libomni_runner.so").createNewFile()
        every { context.applicationContext } returns context
        every { context.applicationInfo } returns ApplicationInfo().apply {
            nativeLibraryDir = nativeDir.absolutePath
        }
        every { context.cacheDir } returns cacheDir
    }

    private class Harness(
        val commands: MutableList<List<String>> = mutableListOf(),
        val redirectedFiles: MutableList<File> = mutableListOf(),
        val env: MutableMap<String, String> = mutableMapOf(),
    )

    /**
     * An executor whose builder is a mock: captures the command line, the
     * redirect targets, and the environment map; [outputText] is written
     * into the (internal) output file at start() time, [stderrText] into
     * the stderr redirect target.
     */
    private fun executorWith(
        process: Process,
        outputText: String? = null,
        stderrText: String? = null,
    ): Pair<OmniRunnerExecutor, Harness> {
        val harness = Harness()
        val builder = mockk<ProcessBuilder>()
        every { builder.environment() } returns harness.env
        every { builder.redirectOutput(any<File>()) } answers {
            harness.redirectedFiles.add(firstArg())
            builder
        }
        every { builder.redirectError(any<File>()) } answers {
            stderrText?.let { firstArg<File>().writeText(it) }
            harness.redirectedFiles.add(firstArg())
            builder
        }
        every { builder.start() } answers {
            outputText?.let { text ->
                val outFlag = harness.commands.last().first { it.startsWith("--output_path=") }
                File(outFlag.removePrefix("--output_path=")).writeText(text)
            }
            process
        }
        val executor = OmniRunnerExecutor().apply {
            builderFactory = { command ->
                harness.commands.add(command)
                builder
            }
        }
        return executor to harness
    }

    @Test
    fun `missing runner binary fails without spawning a process`() = runBlocking {
        assertTrue(File(nativeDir, "libomni_runner.so").delete())
        val executor = OmniRunnerExecutor()

        val result = executor.execute(context, modelFile.absolutePath, audioFile.absolutePath)

        assertTrue(result.isFailure)
        assertTrue(
            "expected the missing-binary cause, got: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("omni_runner binary not found") == true)
    }

    @Test
    fun `command carries the spike contract flags and the library path`() = runBlocking {
        val process = mockk<Process>(relaxed = true)
        every { process.waitFor(any(), any<TimeUnit>()) } returns true
        every { process.exitValue() } returns 0
        val (executor, harness) = executorWith(process, outputText = "trascrizione")

        val result = executor.execute(context, modelFile.absolutePath, audioFile.absolutePath)

        assertTrue(result.isSuccess)
        val command = harness.commands.single()
        assertEquals(File(nativeDir, "libomni_runner.so").absolutePath, command.first())
        assertTrue(command.contains("--backend=cpu"))
        assertTrue(command.contains("--model_name=whisper"))
        assertTrue(command.contains("--model_path=${modelFile.absolutePath}"))
        assertTrue(command.contains("--audio_path=${audioFile.absolutePath}"))
        assertTrue(command.any { it.startsWith("--output_path=") })
        assertTrue(command.any { it.startsWith("--cache_dir=") })
        assertEquals(nativeDir.absolutePath, harness.env["LD_LIBRARY_PATH"])
        // Both streams redirected to files (the pipe-deadlock guard).
        assertEquals(2, harness.redirectedFiles.size)
    }

    @Test
    fun `timeout destroys the process forcibly and fails`() = runBlocking {
        val process = mockk<Process>(relaxed = true)
        every { process.waitFor(any(), any<TimeUnit>()) } returns false
        val (executor, _) = executorWith(process)

        val result = executor.execute(context, modelFile.absolutePath, audioFile.absolutePath)

        assertTrue(result.isFailure)
        assertTrue(
            "expected the timeout cause, got: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("did not finish") == true)
        verify(exactly = 1) { process.destroyForcibly() }
    }

    @Test
    fun `non-zero exit fails with the stderr tail`() = runBlocking {
        val process = mockk<Process>(relaxed = true)
        every { process.waitFor(any(), any<TimeUnit>()) } returns true
        every { process.exitValue() } returns 1
        val (executor, _) = executorWith(process, stderrText = "runner exploded while loading")

        val result = executor.execute(context, modelFile.absolutePath, audioFile.absolutePath)

        assertTrue(result.isFailure)
        val message = result.exceptionOrNull()?.message ?: ""
        assertTrue("expected the exit code, got: $message", message.contains("exited with code 1"))
        assertTrue("expected the stderr tail, got: $message", message.contains("runner exploded"))
    }

    @Test
    fun `zero exit with an empty output file maps to NoTranscriptionProduced`() = runBlocking {
        val process = mockk<Process>(relaxed = true)
        every { process.waitFor(any(), any<TimeUnit>()) } returns true
        every { process.exitValue() } returns 0
        val (executor, _) = executorWith(process)

        val result = executor.execute(context, modelFile.absolutePath, audioFile.absolutePath)

        assertTrue(result.isFailure)
        // TASK-1161 review: silent audio (exit 0, empty output) is the typed
        // no-transcription case, so the pipeline's blank diagnostics work.
        assertTrue(
            "expected NoTranscriptionProduced, got: ${result.exceptionOrNull()?.javaClass?.name}",
            result.exceptionOrNull() is TranscriptionException.NoTranscriptionProduced)
    }

    @Test
    fun `zero exit returns the transcript read from the output file`() = runBlocking {
        val process = mockk<Process>(relaxed = true)
        every { process.waitFor(any(), any<TimeUnit>()) } returns true
        every { process.exitValue() } returns 0
        val (executor, _) = executorWith(process, outputText = "trascrizione di prova")

        val result = executor.execute(context, modelFile.absolutePath, audioFile.absolutePath)

        assertTrue(result.isSuccess)
        assertEquals("trascrizione di prova", result.getOrNull())
    }

    @Test
    fun `cancel destroys the owned process handle`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val process = mockk<Process>(relaxed = true)
        every { process.waitFor(any(), any<TimeUnit>()) } answers {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        // Cancel must not just touch the handle: destroying it is what
        // unblocks the in-flight wait (the real subprocess dies).
        every { process.destroyForcibly() } answers {
            release.countDown()
            process
        }
        val (executor, _) = executorWith(process)

        val deferred = async(Dispatchers.IO) {
            executor.execute(context, modelFile.absolutePath, audioFile.absolutePath)
        }
        assertTrue("runner never started", started.await(5, TimeUnit.SECONDS))
        executor.cancel()
        val result = deferred.await()

        assertTrue(result.isFailure)
        verify(atLeast = 1) { process.destroyForcibly() }
    }
}
