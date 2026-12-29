package com.antivocale.app.transcription

import android.content.Context
import android.content.pm.ApplicationInfo
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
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
        // TASK-1178: the deadline arm and the cancelled guard may both fire;
        // destroyForcibly on an exited process is a no-op, so the count is
        // at-least, not exact.
        verify(atLeast = 1) { process.destroyForcibly() }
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

    /**
     * TASK-1178: cancelling the CALLING coroutine must destroy that call's
     * own subprocess PROMPTLY (not at the waitFor deadline) and never a
     * process another call owns: the tail-race rule, where a benchmark
     * cancel must not reach a transcription that took the lane after the
     * benchmark's own decode finished. Two overlapping executes on one
     * executor; cancel caller 1; only process 1 dies; caller 2's process
     * survives until ITS cancel.
     *
     * PRECONDITION NOTE: production NEVER runs two executes concurrently;
     * LlmManager.transcribeViaRunner serializes every caller behind
     * audioMutex (the single-slot [OmniRunnerExecutor.process] field and
     * the unload-only [OmniRunnerExecutor.cancel] assume it). The overlap
     * here exists solely to prove the watchdog's PER-CALL ownership with
     * two live handles; it is not a sanctioned calling pattern, and the
     * guard works exactly because each call destroys only its own handle.
     */
    @Test
    fun `cancelling the caller destroys only that call's process`() = runBlocking {
        fun heldProcess(started: CountDownLatch, release: CountDownLatch): Process {
            val process = mockk<Process>(relaxed = true)
            every { process.waitFor(any(), any<TimeUnit>()) } answers {
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
                false
            }
            every { process.destroyForcibly() } answers {
                release.countDown()
                process
            }
            return process
        }

        val started1 = CountDownLatch(1)
        val started2 = CountDownLatch(1)
        val release1 = CountDownLatch(1)
        val release2 = CountDownLatch(1)
        val p1 = heldProcess(started1, release1)
        val p2 = heldProcess(started2, release2)
        // Bind each process to ITS CALL, not to start order: the two IO
        // coroutines may start in any order, and ownership assertions must
        // key on the caller. The audio path is the per-call discriminator the
        // builderFactory can see.
        val audio1 = tmp.newFile("call1.wav").apply { writeText("a1") }
        val audio2 = tmp.newFile("call2.wav").apply { writeText("a2") }
        val processByAudio = mapOf(audio1.absolutePath to p1, audio2.absolutePath to p2)
        val executor = OmniRunnerExecutor().apply {
            builderFactory = { command ->
                val audio = command.first { it.startsWith("--audio_path=") }
                    .removePrefix("--audio_path=")
                val builder = mockk<ProcessBuilder>()
                every { builder.environment() } returns mutableMapOf()
                every { builder.redirectOutput(any<File>()) } returns builder
                every { builder.redirectError(any<File>()) } returns builder
                every { builder.start() } answers { processByAudio.getValue(audio) }
                builder
            }
        }

        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val jobs = listOf(
            scope.launch {
                try { executor.execute(context, modelFile.absolutePath, audio1.absolutePath) }
                catch (_: CancellationException) { }
            },
            scope.launch {
                try { executor.execute(context, modelFile.absolutePath, audio2.absolutePath) }
                catch (_: CancellationException) { }
            },
        )
        assertTrue("process 1 never started", started1.await(5, TimeUnit.SECONDS))
        assertTrue("process 2 never started", started2.await(5, TimeUnit.SECONDS))

        jobs[0].cancel()
        // Promptness is the ownership proof: without the per-call watchdog the
        // destroy only lands when the 10-minute waitFor deadline path fires.
        verify(timeout = 2_000, atLeast = 1) { p1.destroyForcibly() }
        verify(exactly = 0) { p2.destroyForcibly() }
        jobs[0].cancelAndJoin()

        jobs[1].cancel()
        verify(timeout = 2_000, atLeast = 1) { p2.destroyForcibly() }
        jobs[1].cancelAndJoin()
        scope.cancel()
    }


    // ---- TASK-1339 AC#2: the persistent compile cache ----

    /** A success process (exit 0, artifact written). */
    private fun successProcess(): Process = mockk<Process>(relaxed = true).also {
        every { it.waitFor(any(), any<TimeUnit>()) } returns true
        every { it.exitValue() } returns 0
    }

    private fun cacheDirFlag(commands: List<List<String>>): String =
        commands.single().first { it.startsWith("--cache_dir=") }.removePrefix("--cache_dir=")

    @Test
    fun `the compile cache is persistent per model dir and survives a successful call`() = runBlocking {
        val process = successProcess()
        val (executor, harness) = executorWith(process, outputText = "trascrizione")

        val result = executor.execute(context, modelFile.absolutePath, audioFile.absolutePath)

        assertTrue(result.isSuccess)
        val used = cacheDirFlag(harness.commands)
        assertTrue("expected the omni_runner_cache root, got: $used",
            used.contains("omni_runner_cache"))
        assertTrue("a successful call keeps the compiled artifact",
            File(used).isDirectory)
    }

    @Test
    fun `a failed call wipes the persistent compile cache`() = runBlocking {
        // A destroyed process can die mid-cache-write (review F3): the
        // per-call temp carried no state by construction, the persistent
        // dir does, so the failure arm must clear it.
        val process = mockk<Process>(relaxed = true)
        every { process.waitFor(any(), any<TimeUnit>()) } returns true
        every { process.exitValue() } returns 1
        val (executor, harness) = executorWith(process)
        // Plant a would-be cache artifact inside the dir the call will use
        // (the SAME identity key production derives: path + length + mtime).
        val pathKey = modelFile.parentFile!!.absolutePath
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val expected = File(File(cacheDir, "omni_runner_cache"),
            pathKey + "__" + modelFile.length() + "x" + modelFile.lastModified())
        expected.mkdirs()
        File(expected, "compiled.artifact").writeText("half-written")

        val result = executor.execute(context, modelFile.absolutePath, audioFile.absolutePath)

        assertTrue(result.isFailure)
        assertEquals(expected.absolutePath, cacheDirFlag(harness.commands))
        assertFalse("the half-written artifact must not survive a failed call",
            File(expected, "compiled.artifact").exists())
    }


    /**
     * TASK-1339 review round (coordinator PUNTO 1): a revision update or a
     * delete-and-re-download rewrites the bundle bytes under the SAME path;
     * the compile cache keyed on the path alone would serve a foreign
     * binary's artifact (silent wrong text or a crash, invisible to the
     * wipe-on-failure when the runner exits 0). Same path, rewritten file:
     * the OLD cache dir must NOT be reused, and must be removed so stale
     * identities never accumulate.
     */
    @Test
    fun `a rewritten bundle under the same path is never served the old cache`() = runBlocking {
        val first = successProcess()
        val (executor1, harness1) = executorWith(first, outputText = "prima")
        val r1 = executor1.execute(context, modelFile.absolutePath, audioFile.absolutePath)
        assertTrue(r1.isSuccess)
        val firstCache = cacheDirFlag(harness1.commands)

        // Same path, DIFFERENT bytes (a revision update's shape).
        modelFile.writeText("modello-aggiornato-con-rivisione")
        val second = successProcess()
        val (executor2, harness2) = executorWith(second, outputText = "dopo")
        val r2 = executor2.execute(context, modelFile.absolutePath, audioFile.absolutePath)
        assertTrue(r2.isSuccess)
        val secondCache = cacheDirFlag(harness2.commands)

        assertFalse("the old identity's cache must not be reused",
            secondCache == firstCache)
        assertFalse("the stale identity's dir must be removed",
            File(firstCache).exists())
        assertTrue("the new identity's dir must survive", File(secondCache).isDirectory)
        assertEquals("both identities live under the SAME path root",
            File(firstCache).parent, File(secondCache).parent)
    }

    @Test
    fun `when the persistent cache cannot be created the fallback temp dies with the call`() = runBlocking {
        // A modelPath with no parent (persistentCacheDir's null arm) routes
        // the call to the historical per-call temp; that temp must still be
        // deleted here (the ownership rule the simplify review asked as a
        // value, not a name convention).
        val process = successProcess()
        val (executor, harness) = executorWith(process, outputText = "trascrizione")

        val result = executor.execute(context, "cohere-nano.litertlm", audioFile.absolutePath)

        assertTrue(result.isSuccess)
        val used = cacheDirFlag(harness.commands)
        assertTrue("expected the per-call fallback, got: $used",
            File(used).name.startsWith("omni_cache_"))
        assertFalse("the fallback temp must die with the call", File(used).exists())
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
