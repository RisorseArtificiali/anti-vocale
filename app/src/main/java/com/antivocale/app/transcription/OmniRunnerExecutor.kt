package com.antivocale.app.transcription

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * TASK-1161: runs the CI-built omni_runner binary (fetched by
 * scripts/fetch-omni-runner.sh into main jniLibs, landing in
 * nativeLibraryDir as libomni_runner.so) as a single-shot subprocess for
 * in-app Cohere Transcribe 2.0 Nano (.litertlm Speech2Text bundle)
 * transcription.
 *
 * Contract: [execute] starts the runner with --backend=cpu
 * --model_name=whisper plus the model, audio, output, and cache paths,
 * waits under a deadline, and returns the transcript read from the output
 * FILE (never from the process stream: the file is the runner's own
 * success artifact). Non-zero exit, timeout, or an absent or empty output
 * file is a failure with a diagnostic message.
 *
 * Accepted cost: cancellation yields NO partial text. The runner
 * accumulates its 30s windows internally and flushes only at the end, so a
 * cancelled run (the per-call watchdog, the deadline, or the external
 * [cancel]) destroys the process and the whole transcript is lost; a later
 * retry restarts from zero.
 *
 * Fable conditions honored from the spike review:
 * - stdout/stderr are redirected to files, so a chatty runner cannot fill
 *   the pipe buffer and deadlock the parent (the classic 64K hang);
 * - the transcript is taken ONLY from the output file after a zero exit;
 * - the waitFor(timeout) watchdog bounds every run;
 * - both the watchdog and [cancel] kill via destroyForcibly on the OWNED
 *   [Process] handle, never a name scan (the spike proved pgrep -f
 *   self-matches the app process).
 */
class OmniRunnerExecutor @Inject constructor() {

    private val tag = "OmniRunnerExecutor"

    /**
     * The one live subprocess handle. TASK-1178: read only by the
     * unload-only [cancel] (the authoritative teardown); per-call
     * cancellation destroys each call's own handle inside [execute].
     */
    @Volatile
    private var process: Process? = null

    /**
     * Test seam: produces the [ProcessBuilder] for a command line (the
     * NativeKeepAlive idleUnloadWindowHook settable-seam precedent). Tests
     * substitute a mock builder so no real process is spawned.
     */
    @VisibleForTesting
    internal var builderFactory: (List<String>) -> ProcessBuilder =
        { command -> ProcessBuilder(command) }

    /**
     * Transcribes [audioPath] with the runner binary found in the app's
     * nativeLibraryDir, using the model at [modelPath].
     *
     * @param audioDurationMs the source duration when the caller knows it;
     *   when 5x it exceeds the default deadline ([DEFAULT_DEADLINE_MS]) the
     *   deadline scales with the audio, so a long file is not cut off at the
     *   fixed floor.
     * @return the full transcript, or a failure naming the runner's exit,
     *   the timeout, or the missing artifact.
     */
    suspend fun execute(
        context: Context,
        modelPath: String,
        audioPath: String,
        audioDurationMs: Long = 0L,
    ): Result<String> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
        val runner = File(nativeDir, RUNNER_LIBRARY_NAME)
        if (!runner.exists()) {
            return@withContext Result.failure(IllegalStateException(
                "omni_runner binary not found at ${runner.absolutePath}; " +
                    "this lane requires a build whose environment ran " +
                    "scripts/fetch-omni-runner.sh (TASK-1161)"))
        }

        val outputFile = File.createTempFile("omni_out_", ".txt", appContext.cacheDir)
        val stderrFile = File.createTempFile("omni_stderr_", ".log", appContext.cacheDir)
        val stdoutFile = File.createTempFile("omni_stdout_", ".log", appContext.cacheDir)
        // TASK-1339 AC#2: the compile cache is now PERSISTENT per model dir
        // (the pre-chunking lane was whole-file, one invocation per run, so
        // a per-call temp cache never amortized; chunked lane = N
        // invocations per run, and recompiling the bundle per chunk would
        // dominate the chunk time). Lives under the app cache dir, so the
        // system's cache pressure can reclaim it; creation failure falls
        // back to the historical per-call temp dir.
        val persistentCache = persistentCacheDir(appContext, modelPath)
        // Ownership as a VALUE, not a naming convention (simplify review):
        // only the fallback temp dir is per-call and dies with this call.
        val cacheIsPerCall = persistentCache == null
        val effectiveCacheDir = persistentCache ?: perCallCacheDir(appContext)
        // TASK-1339 AC#2 review F3: a call the watchdog or the cancellation
        // guard destroyed may have died MID-CACHE-WRITE; the per-call temp
        // carried no state by construction, the persistent dir now does, so
        // a failed call wipes it (the next chunk recompiles once instead of
        // consuming a half-written artifact).
        var runnerSucceeded = false

        try {
            Log.i(tag, "executing omni_runner for $audioPath (model $modelPath)")
            val command = listOf(
                runner.absolutePath,
                // One source of truth for the lane's provider: the persisted
                // benchmark row (BenchmarkManager) derives from this same
                // constant (TASK-1178 finding 3).
                "--backend=${InferenceProvider.CPU}",
                "--model_name=whisper",
                "--model_path=$modelPath",
                "--audio_path=$audioPath",
                "--output_path=${outputFile.absolutePath}",
                "--cache_dir=${effectiveCacheDir.absolutePath}",
            )
            val builder = builderFactory(command)
            // Fable guard: redirect BOTH streams to files; reading them from
            // pipe buffers would deadlock once the runner logs past 64K.
            builder.redirectOutput(stdoutFile)
            builder.redirectError(stderrFile)
            builder.environment()[ENV_LD_LIBRARY_PATH] = nativeDir.absolutePath

            val started: Process = try {
                builder.start()
            } catch (e: Exception) {
                return@withContext Result.failure(IllegalStateException(
                    "omni_runner failed to start: ${e.message}", e))
            }
            process = started

            // TASK-1178: the per-call cancellation watchdog. The blocking
            // waitFor below does not respond to coroutine cancellation, so a
            // sibling coroutine whose finally destroys THIS call's process
            // handle makes cancellation both prompt and precisely scoped: a
            // cancelled caller can never take down a subprocess another call
            // owns (the tail race: a user transcription that took the lane
            // after a benchmark's own decode finished must survive the
            // benchmark's cancel). ATOMIC start guarantees the guard runs its
            // finally even when cancellation lands while it is being created;
            // destroyForcibly on an already-exited process is a no-op, so the
            // fire-after-exit windows are safe.
            coroutineScope {
                // TASK-1178: the guard destroys THIS call's own process when
                // its caller is cancelled (see cancellationGuard for the
                // ATOMIC rationale and the tail-race scoping rule).
                val guard = cancellationGuard(started)
                try {
                    val deadlineMs = maxOf(DEFAULT_DEADLINE_MS, audioDurationMs * DURATION_HEADROOM_FACTOR)
                    val exited = started.waitFor(deadlineMs, TimeUnit.MILLISECONDS)
                    if (!exited) {
                        started.destroyForcibly()
                        return@coroutineScope Result.failure(IllegalStateException(
                            "omni_runner did not finish in ${deadlineMs / 1000}s " +
                                "(audio ${audioDurationMs}ms); process destroyed"))
                    }

                    val exitCode = started.exitValue()
                    if (exitCode != 0) {
                        val stderrTail = readTail(stderrFile, STDERR_TAIL_CHARS)
                        return@coroutineScope Result.failure(IllegalStateException(
                            "omni_runner exited with code $exitCode" +
                                if (stderrTail.isBlank()) "" else "; stderr: $stderrTail"))
                    }

                    // Output-only-from-file: a zero exit with no artifact is a
                    // failure, not an empty transcript. Read once: the text is
                    // both the blankness check and the payload.
                    val text = if (outputFile.exists()) outputFile.readText() else ""
                    if (text.isBlank()) {
                        // TASK-1161 review: silent audio produces exactly this case
                        // (exit 0, empty output); map it to the pipeline's typed
                        // no-transcription exception so blank diagnostics work.
                        Log.w(tag, "omni_runner exited 0 with empty output; " +
                            "stdout: ${readTail(stdoutFile, STDERR_TAIL_CHARS)}")
                        return@coroutineScope Result.failure(
                            TranscriptionException.NoTranscriptionProduced())
                    }
                    Result.success(text).also { runnerSucceeded = true }
                } finally {
                    guard.cancel()
                }
            }
        } finally {
            process = null
            outputFile.delete()
            stderrFile.delete()
            stdoutFile.delete()
            // The persistent cache dir SURVIVES a SUCCESSFUL call (the
            // cross-chunk, cross-run compile cache); the fallback temp dir
            // dies with every call, and a FAILED call wipes the persistent
            // one (review F3: the destroyed-process mid-write case).
            when {
                cacheIsPerCall -> effectiveCacheDir.deleteRecursively()
                !runnerSucceeded -> effectiveCacheDir.deleteRecursively()
            }
        }
    }

    /**
     * TASK-1339 AC#2: the runner's compile cache, one dir per model bundle,
     * so chunked invocations and later runs reuse the compiled artifact
     * instead of recompiling per process. The key is the bundle parent's
     * ABSOLUTE PATH (sanitized: a bare dir NAME is not an identity across
     * entries, LlmTranscriptionBackend's own gate-warning says so) PLUS the
     * bundle FILE's identity, length and lastModified: a revision update or
     * a delete-and-re-download rewrites the bytes under the SAME path
     * (TASK-1226/1351), and serving a foreign binary's compile cache is the
     * worst case, silent wrong text or a crash, invisible to the
     * wipe-on-failure when the runner still exits 0. Path+length+mtime cost
     * nothing and change on every rewrite; cache dirs of STALE identities
     * under the same path are removed when the new one is born, so they
     * never accumulate. Null when the dir cannot be created: the caller
     * falls back to the historical per-call temp dir, never fails the
     * request on a cache concern.
     */
    private fun persistentCacheDir(context: Context, modelPath: String): File? {
        val parentPath = File(modelPath).parentFile?.absolutePath
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val bundle = File(modelPath)
        // length()/lastModified() answer 0 (never throw) for a missing
        // file: gate on isFile so the honest fallback is the per-call
        // temp dir, not a colliding 0x0 identity.
        if (!bundle.isFile) return null
        val identity = bundle.length().toString() + "x" + bundle.lastModified()
        val pathKey = parentPath.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val key = pathKey + "__" + identity
        return runCatching {
            val root = File(context.cacheDir, CACHE_ROOT)
            val dir = File(root, key).apply { mkdirs() }
            // Stale identities under the same path go when the new one is
            // born; other paths' dirs are never touched.
            root.listFiles()?.forEach { stale ->
                // The identity token opens with the (numeric) file length:
                // requiring a digit after the prefix keeps a path whose
                // sanitized form PREFIXES another's (x/a vs x/a__b) from
                // sweeping a foreign dir as stale.
                val suffix = stale.name.removePrefix(pathKey + "__")
                if (stale.name.startsWith(pathKey + "__") &&
                    stale.name != key && suffix.isNotEmpty() && suffix.first().isDigit()
                ) {
                    stale.deleteRecursively()
                }
            }
            dir
        }.getOrNull()?.takeIf { it.isDirectory }
    }

    /** The historical per-call cache dir: isolated, dies with the call. */
    private fun perCallCacheDir(context: Context): File =
        File.createTempFile("omni_cache_", ".dir", context.cacheDir)
            .also { it.delete() }
            .also { it.mkdirs() }

    /**
     * TASK-1178: the per-call cancellation guard. ATOMIC start guarantees the
     * guard reaches its destroy finally even when cancellation lands while the
     * guard is being created (DEFAULT start would cancel it unstarted and
     * leave the blocking waitFor stuck until the deadline). The destroy is
     * unconditional: destroyForcibly on an already-exited process is a no-op,
     * so the timeout arm's own destroy plus this one are both safe. The
     * @OptIn stays on this private helper so callers of [execute] see no
     * delicate-API requirement: the concern is purely internal.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private fun CoroutineScope.cancellationGuard(started: Process): Job =
        launch(start = CoroutineStart.ATOMIC) {
            try {
                awaitCancellation()
            } finally {
                started.destroyForcibly()
            }
        }

    /**
     * Kills the in-flight runner subprocess. TASK-1178: this is now the
     * UNLOAD-ONLY teardown (LlmManager.unload's authoritative kill); the
     * caller-cancellation path is the per-call guard inside [execute].
     * Reaches ONLY the owned [Process] handle: a pgrep-style name scan would
     * self-match the app process (proven in the spike).
     */
    fun cancel() {
        process?.destroyForcibly()
    }

    private fun readTail(file: File, maxChars: Int): String {
        val text = runCatching { file.readText() }.getOrDefault("")
        return if (text.length <= maxChars) text else text.takeLast(maxChars)
    }

    companion object {
        private const val RUNNER_LIBRARY_NAME = "libomni_runner.so"
        private const val ENV_LD_LIBRARY_PATH = "LD_LIBRARY_PATH"

        /** TASK-1339 AC#2: the persistent compile-cache root under cacheDir. */
        private const val CACHE_ROOT = "omni_runner_cache"


        /** Deadline floor: generous against first-load model compilation. */
        private const val DEFAULT_DEADLINE_MS = 10 * 60_000L

        /** Deadline scaling for long audio: the runner works at better than
         *  5x real time on the spike device, so 5x is a safe ceiling. */
        private const val DURATION_HEADROOM_FACTOR = 5L

        private const val STDERR_TAIL_CHARS = 2000

        /** The binary this executor requires, resolved against a context. */
        fun runnerBinary(context: Context): File =
            File(context.applicationInfo.nativeLibraryDir, RUNNER_LIBRARY_NAME)

        /**
         * TASK-1161: the ONE presence probe, the derivation every hide
         * site ([BuiltInBackendIds.hiddenOnThisBuild]) feeds. The binary
         * is present only on builds whose environment ran
         * scripts/fetch-omni-runner.sh (the playStore CI lanes; the
         * fdroid channel never does, so the entry hides there by design).
         * Absence is silent at runtime (the entry just hides), which is
         * why CI guards the playStore artifacts instead (TASK-1228: the
         * silence hid the lane for two releases). The answer is
         * install-stable (nativeLibraryDir is fixed at install time), so
         * it is computed once per install path and memoized: render loops
         * call this per item and per recomposition.
         */
        private val presenceCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        fun runnerPresent(context: Context): Boolean {
            // Null-safe: a JVM-test double (or any context without native
            // library info) answers "absent", and computeIfAbsent refuses
            // null keys (the 17-test shortcut/alias battery collapse).
            val dir = context.applicationInfo?.nativeLibraryDir ?: return false
            return presenceCache.computeIfAbsent(dir) {
                File(dir, RUNNER_LIBRARY_NAME).exists()
            }
        }
    }
}
