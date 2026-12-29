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
import org.junit.Assert.assertNotEquals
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
    /**
     * The single-call form of [stubbedExecutor] (the simplify round folded
     * the two builders into one; every spawn stubbing now lives there).
     */
    private fun executorWith(
        process: Process,
        outputText: String? = null,
        stderrText: String? = null,
    ): Pair<OmniRunnerExecutor, Harness> =
        stubbedExecutor(CallStub(process, outputText, stderrText))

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


    // ---- TASK-1363: the request-scoped compile cache ----

    /** A success process (exit 0, artifact written). */
    private fun successProcess(): Process = mockk<Process>(relaxed = true).also {
        every { it.waitFor(any(), any<TimeUnit>()) } returns true
        every { it.exitValue() } returns 0
    }

    private fun cacheDirFlag(commands: List<List<String>>): String =
        cacheDirFlagAt(commands, 0)

    private fun cacheDirFlagAt(commands: List<List<String>>, index: Int): String =
        commands[index].first { it.startsWith("--cache_dir=") }.removePrefix("--cache_dir=")

    /** One stubbed runner invocation: its process and its artifacts. */
    private class CallStub(
        val process: Process,
        val outputText: String? = null,
        val stderrText: String? = null,
    )

    /**
     * An executor whose builder serves the stubbed invocations IN ORDER,
     * one per spawn: the multi-call pins (chunks 2..N, failure then
     * retry) need per-call processes and artifacts on ONE executor.
     */
    private fun stubbedExecutor(vararg calls: CallStub): Pair<OmniRunnerExecutor, Harness> {
        val harness = Harness()
        val pending = calls.toMutableList()
        val executor = OmniRunnerExecutor().apply {
            builderFactory = { command ->
                harness.commands.add(command)
                val stub = pending.removeAt(0)
                val builder = mockk<ProcessBuilder>()
                every { builder.environment() } returns harness.env
                every { builder.redirectOutput(any<File>()) } answers {
                    harness.redirectedFiles.add(firstArg())
                    builder
                }
                every { builder.redirectError(any<File>()) } answers {
                    stub.stderrText?.let { firstArg<File>().writeText(it) }
                    harness.redirectedFiles.add(firstArg())
                    builder
                }
                every { builder.start() } answers {
                    stub.outputText?.let { text ->
                        val outFlag = command.first { it.startsWith("--output_path=") }
                        File(outFlag.removePrefix("--output_path=")).writeText(text)
                    }
                    stub.process
                }
                builder
            }
        }
        return executor to harness
    }

    /**
     * AC#1: the compile cache lives for ONE transcription request. Chunks
     * 2..N reuse the dir chunk 1 wrote (the cross-chunk amortization is
     * the whole point), and the request's close removes the dir AND the
     * root, so nothing rests under omni_runner_cache between requests.
     */
    @Test
    fun `chunks past the first reuse the cache chunk 1 wrote, and the request close removes it`() = runBlocking {
        val (executor, harness) = stubbedExecutor(
            CallStub(successProcess(), outputText = "primo"),
            CallStub(successProcess(), outputText = "secondo"))
        val lease = executor.beginRequestCache()

        assertTrue(executor.execute(context, modelFile.absolutePath, audioFile.absolutePath).isSuccess)
        assertTrue(executor.execute(context, modelFile.absolutePath, audioFile.absolutePath).isSuccess)

        val chunk1 = cacheDirFlagAt(harness.commands, 0)
        val chunk2 = cacheDirFlagAt(harness.commands, 1)
        assertTrue("expected the omni_runner_cache root, got: $chunk1",
            chunk1.contains("omni_runner_cache"))
        assertEquals("every chunk of the request shares ONE dir", chunk1, chunk2)
        assertTrue("the compiled artifact stays for the next chunk",
            File(chunk1).isDirectory)

        lease.close()
        assertFalse("the request's end removes the compile cache", File(chunk1).exists())
        assertFalse("at rest the root holds no footprint at all",
            File(cacheDir, "omni_runner_cache").exists())
    }

    /**
     * The failed-call wipe (TASK-1339 review F3) survives the new
     * lifetime: a chunk the watchdog or the cancellation guard destroyed
     * can die mid-cache-write, so the failed call clears the leased dir
     * and the next chunk re-materializes the SAME key (one recompile, no
     * half-written artifact consumed).
     */
    @Test
    fun `a failed chunk wipes the lease dir and the next chunk re-materializes the same key`() = runBlocking {
        val failing = mockk<Process>(relaxed = true)
        every { failing.waitFor(any(), any<TimeUnit>()) } returns true
        every { failing.exitValue() } returns 1
        val (executor, harness) = stubbedExecutor(
            CallStub(failing),
            CallStub(successProcess(), outputText = "secondo"))
        val lease = executor.beginRequestCache()

        assertTrue(executor.execute(context, modelFile.absolutePath, audioFile.absolutePath).isFailure)
        val wiped = cacheDirFlagAt(harness.commands, 0)
        assertFalse("the half-written cache must not survive a failed call", File(wiped).exists())

        assertTrue(executor.execute(context, modelFile.absolutePath, audioFile.absolutePath).isSuccess)
        assertEquals("the lease re-materializes the SAME key for the next chunk",
            wiped, cacheDirFlagAt(harness.commands, 1))
        lease.close()
        // Code review (TASK-1363): a request that ENDS on the failure arm
        // leaves no empty root behind either (close() remembers the root).
        assertFalse("no empty root residue after a failed request",
            File(cacheDir, "omni_runner_cache").exists())
    }

    /**
     * The TASK-1339 review PUNTO 1 lesson rides the new lifetime: a
     * bundle rewritten WITHIN a request (same path, different bytes) is
     * never served the old identity's dir; the lease re-keys, removing
     * the old dir so stale identities never accumulate.
     */
    @Test
    fun `a bundle rewritten within the request is never served the old identity's cache`() = runBlocking {
        val (executor, harness) = stubbedExecutor(
            CallStub(successProcess(), outputText = "prima"),
            CallStub(successProcess(), outputText = "dopo"))
        val lease = executor.beginRequestCache()

        assertTrue(executor.execute(context, modelFile.absolutePath, audioFile.absolutePath).isSuccess)
        val firstDir = cacheDirFlagAt(harness.commands, 0)

        // Same path, DIFFERENT bytes (a mid-request rewrite's shape).
        modelFile.writeText("modello-aggiornato-con-rivisione")
        assertTrue(executor.execute(context, modelFile.absolutePath, audioFile.absolutePath).isSuccess)
        val secondDir = cacheDirFlagAt(harness.commands, 1)

        assertNotEquals("the old identity's cache must not be reused", firstDir, secondDir)
        assertFalse("the old identity's dir is removed", File(firstDir).exists())
        assertTrue("the new identity's dir serves the request", File(secondDir).isDirectory)
        assertEquals("both identities live under the SAME path root",
            File(firstDir).parent, File(secondDir).parent)
        lease.close()
        assertFalse("the request's close removes the new identity's dir too",
            File(secondDir).exists())
    }

    /**
     * AC#2's timeout arm at the executor level: the per-call watchdog
     * destroys the hung process AND the leased cache is wiped, so a timed
     * out chunk never leaves the artifact behind.
     */
    @Test
    fun `the timeout arm destroys the process and wipes the leased cache`() = runBlocking {
        val hung = mockk<Process>(relaxed = true)
        every { hung.waitFor(any(), any<TimeUnit>()) } returns false
        val (executor, harness) = stubbedExecutor(CallStub(hung))
        val lease = executor.beginRequestCache()

        val result = executor.execute(context, modelFile.absolutePath, audioFile.absolutePath)

        assertTrue(result.isFailure)
        assertTrue("expected the timeout cause, got: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("did not finish") == true)
        verify(atLeast = 1) { hung.destroyForcibly() }
        assertFalse("the request's timeout arm leaves no cache",
            File(cacheDirFlagAt(harness.commands, 0)).exists())
        lease.close()
    }

    /**
     * AC#3: without an armed lease NO call persists anything under the
     * cache root. The benchmark lane and the whole-file arm (one
     * invocation, no cross-chunk amortization to protect) get the
     * historical per-call temp dir, which dies with the call.
     */
    @Test
    fun `a call without a lease keeps nothing at rest under the cache root`() = runBlocking {
        val (executor, harness) = executorWith(successProcess(), outputText = "trascrizione")

        val result = executor.execute(context, modelFile.absolutePath, audioFile.absolutePath)

        assertTrue(result.isSuccess)
        val used = cacheDirFlag(harness.commands)
        assertTrue("expected the per-call fallback, got: $used",
            File(used).name.startsWith("omni_cache_"))
        assertFalse("the fallback temp must die with the call", File(used).exists())
        val root = File(cacheDir, "omni_runner_cache")
        assertFalse("no compile cache rests between requests",
            root.exists() && root.listFiles()?.isNotEmpty() == true)
    }

    /**
     * AC#2: a leftover from a killed process (the request scope's close
     * never ran) is swept at app start. The sweep removes the WHOLE root,
     * which holds nothing but request-scoped caches; no key matching, so
     * the old prefix-collision hazard cannot arise here either.
     */
    @Test
    fun `the startup sweep removes a leftover cache root from a killed process`() {
        val leftover = File(File(cacheDir, "omni_runner_cache"), "stale__123x456")
            .apply { mkdirs() }
        File(leftover, "compiled.artifact").writeText("orphaned")
        // Older than the grace: the write is from the DEAD process, not a
        // request this process just started.
        File(cacheDir, "omni_runner_cache").setLastModified(
            System.currentTimeMillis() - 61_000L)

        OmniRunnerExecutor.sweepOrphanedCaches(cacheDir)

        assertFalse("the orphaned compile cache must not survive a process death",
            leftover.exists())
        assertFalse("the whole cache root goes", File(cacheDir, "omni_runner_cache").exists())
    }

    /**
     * The code-review grace: a root touched within the grace window may
     * belong to a request this process just started (share/Tasker
     * auto-start racing the IO launch); the sweep skips it this start and
     * the next one takes it.
     */
    @Test
    fun `the startup sweep skips a root written inside the grace window`() {
        val live = File(File(cacheDir, "omni_runner_cache"), "fresh__9x9")
            .apply { mkdirs() }
        File(live, "compiled.artifact").writeText("in use")

        OmniRunnerExecutor.sweepOrphanedCaches(cacheDir)

        assertTrue("a live request's cache must not be swept mid-compile", live.exists())
        assertTrue("the root stays for the next start", File(cacheDir, "omni_runner_cache").exists())
    }

    /**
     * A planted orphan dir at the exact key the executor derives for
     * [modelFile], holding the half-written artifact a process death
     * mid-chunk would leave. The derivation mirrors the private
     * cacheKeyFor on purpose: the pin must plant at the very path the
     * executor resolves, so a key-format drift breaks the pin instead of
     * hiding behind a test seam.
     */
    private fun plantedDeadProcessOrphan(): File {
        val parent = requireNotNull(modelFile.parentFile) { "fixture model file lost its parent dir" }
        val pathKey = parent.absolutePath
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val orphan = File(File(cacheDir, "omni_runner_cache"),
            pathKey + "__" + modelFile.length() + "x" + modelFile.lastModified())
        orphan.mkdirs()
        File(orphan, "compiled.artifact").writeText("half-written by the dead process")
        return orphan
    }

    /**
     * Round 2: a lease never inherits content it did not write. A process
     * death mid-chunk-1 leaves a keyed dir at the SAME key this request's
     * first chunk resolves; adopting it would hand the runner a
     * half-written artifact (the case the failed-call wipe exists to
     * prevent) and mkdirs on the existing child would leave the root's
     * mtime stale, breaking the sweep grace's premise. The first
     * materialization removes the pre-existing dir; chunks 2..N reuse.
     */
    @Test
    fun `a lease never inherits an orphan dir planted at its own key`() = runBlocking {
        val orphan = plantedDeadProcessOrphan()
        val (executor, harness) = stubbedExecutor(
            CallStub(successProcess(), outputText = "primo"),
            CallStub(successProcess(), outputText = "secondo"))
        val lease = executor.beginRequestCache()
        try {
            assertTrue(executor.execute(context, modelFile.absolutePath, audioFile.absolutePath).isSuccess)

            assertFalse("the dead process's half-written artifact must not reach the runner",
                File(orphan, "compiled.artifact").exists())
            assertTrue("chunk 1 still gets a usable cache dir",
                File(cacheDirFlagAt(harness.commands, 0)).isDirectory)

            assertTrue(executor.execute(context, modelFile.absolutePath, audioFile.absolutePath).isSuccess)
            assertEquals("chunks 2..N reuse the dir the lease wrote",
                cacheDirFlagAt(harness.commands, 0), cacheDirFlagAt(harness.commands, 1))
        } finally {
            lease.close()
        }
    }

    /**
     * Round 2, the sweep-grace premise made testable: the first chunk's
     * removal-and-recreation refreshes the root's mtime, so a request that
     * starts on top of an AGED orphan (beyond the grace) is not swept
     * mid-compile when the startup sweep runs right after it.
     */
    @Test
    fun `a chunk starting on an aged orphan refreshes the root past the sweep's grace`() = runBlocking {
        val orphan = plantedDeadProcessOrphan()
        val root = File(cacheDir, "omni_runner_cache")
        root.setLastModified(System.currentTimeMillis() - 61_000L)
        val (executor, _) = stubbedExecutor(CallStub(successProcess(), outputText = "primo"))
        val lease = executor.beginRequestCache()
        try {
            assertTrue(executor.execute(context, modelFile.absolutePath, audioFile.absolutePath).isSuccess)

            OmniRunnerExecutor.sweepOrphanedCaches(cacheDir)

            assertTrue("the refreshed root must not be swept mid-request", root.exists())
        } finally {
            lease.close()
        }
    }

    /**
     * Round 2, the code-review corner: a PARTIALLY unremovable orphan (the
     * keyed dir made non-writable, so its artifact cannot be unlinked) is
     * never adopted either, and since no entry left the root its mtime did
     * not refresh, so the lease cannot pretend otherwise: the call falls
     * back to the per-call temp and the next chunk retries the
     * materialization (a cache concern never fails the request).
     */
    @Test
    fun `an unremovable orphan at the key falls back to the per-call temp`() = runBlocking {
        val orphan = plantedDeadProcessOrphan()
        assertTrue(orphan.setWritable(false))
        try {
            val (executor, harness) = stubbedExecutor(CallStub(successProcess(), outputText = "primo"))
            val lease = executor.beginRequestCache()

            assertTrue(executor.execute(context, modelFile.absolutePath, audioFile.absolutePath).isSuccess)
            val used = cacheDirFlagAt(harness.commands, 0)
            assertTrue("the unremovable orphan must not be adopted, got: $used",
                File(used).name.startsWith("omni_cache_"))
            assertFalse("the per-call temp still dies with the call", File(used).exists())
            assertTrue("the orphan stays for the next chunk's retry", orphan.exists())
            lease.close()
        } finally {
            orphan.setWritable(true)
            orphan.deleteRecursively()
        }
    }

    /**
     * Round 2: a bundle path that answers no identity key (no parent dir)
     * routes the call to the per-call temp, which must still die with the
     * call (the ownership rule the simplify review asked as a value, not a
     * naming convention).
     */
    @Test
    fun `a bundle path with no identity key gets the per-call temp dir, which dies with the call`() = runBlocking {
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
