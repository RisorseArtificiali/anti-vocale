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
        // TASK-1363: the compile cache lives for ONE transcription request.
        // The request scope that brackets the chunks arms a lease
        // ([beginRequestCache] through LlmManager); this call resolves its
        // dir from that lease, so chunk 1 materializes the keyed dir and
        // chunks 2..N reuse it. Without a lease (the benchmark lane, the
        // whole-file arm) the call takes the historical per-call temp dir
        // and nothing rests on disk after it.
        val lease = activeRequestCache
        // TASK-1339 AC#2 review F3: a call the watchdog or the cancellation
        // guard destroyed may have died MID-CACHE-WRITE, so a failed call
        // wipes the dir it used (the next chunk recompiles once instead of
        // consuming a half-written artifact).
        var runnerSucceeded = false
        var cacheDirInUse: File? = null

        try {
            Log.i(tag, "executing omni_runner for $audioPath (model $modelPath)")
            val effectiveCacheDir = resolveCacheDir(appContext, modelPath, lease)
                .also { cacheDirInUse = it }
            // Idempotent (TASK-1363): the dir lives under cacheDir, which the
            // system (or the startup sweep's residual scheduler window) can
            // reclaim at any moment; every spawn guarantees the dir exists,
            // so a vanished dir costs one recompile, never a failed spawn.
            effectiveCacheDir.mkdirs()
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
            // TASK-1363 ownership: the LEASED dir survives a successful call
            // (chunks 2..N of the same request reuse it; the lease's
            // [RunnerRequestCache.close] removes it when the request ends)
            // and a failed call wipes it, re-materialized on the next chunk.
            // Every other dir is a per-call temp that dies with the call.
            val usedDir = cacheDirInUse
            when {
                usedDir == null -> {}
                lease != null && lease.dir === usedDir && runnerSucceeded -> {}
                lease != null && lease.dir === usedDir -> {
                    usedDir.deleteRecursively()
                    lease.dir = null
                }
                else -> usedDir.deleteRecursively()
            }
        }
    }

    /**
     * TASK-1363: the armed request lease (see [RunnerRequestCache]); set by
     * [beginRequestCache] from the request scope, cleared by the lease's
     * [RunnerRequestCache.close]. Requests serialize on the orchestrator's
     * runMutex and calls on LlmManager's audioMutex, so at most one lease
     * is armed at any time.
     */
    @Volatile
    private var activeRequestCache: RunnerRequestCache? = null

    /**
     * TASK-1363: arms the request-scoped compile-cache lease. The ONE
     * caller is the request scope that brackets the runner chunks (the
     * orchestrator's pipeline, through LlmTranscriptionBackend and
     * LlmManager): [execute] resolves its cache dir from the armed lease
     * so chunks 2..N reuse what chunk 1 wrote, and the lease's
     * [RunnerRequestCache.close] removes the dir when the request ends.
     */
    fun beginRequestCache(): RunnerRequestCache =
        RunnerRequestCache().also { activeRequestCache = it }

    /**
     * TASK-1363: the request-scoped compile-cache lease. The request scope
     * that brackets the runner chunks arms it via [beginRequestCache] and
     * MUST close it on every arm of the request (success, failure,
     * cancellation, timeout): close() removes the dir the request wrote
     * (and the cache root when it empties), so nothing rests under
     * [CACHE_ROOT] between requests. A FAILED call wipes the dir inside
     * [execute] (the TASK-1339 mid-cache-write concern) and the lease
     * re-materializes it on the next chunk; a bundle rewritten
     * mid-request re-keys the lease (the old dir is removed, never served
     * to the new bytes).
     */
    inner class RunnerRequestCache : AutoCloseable {
        /**
         * The dir this lease owns; null until the first chunk arms it, and
         * re-null after a failed chunk's wipe (the next chunk re-materializes
         * the same key).
         */
        internal var dir: File? = null

        /**
         * The cache root, remembered at the first materialization so a
         * request that ENDS on a failed chunk (dir already wiped) still
         * leaves no empty root behind (code review, TASK-1363).
         */
        internal var rootDir: File? = null

        /** The request ended: remove the dir and disarm the lease. */
        override fun close() {
            dir?.deleteRecursively()
            // The root goes when it empties: an empty root is not a
            // compile cache, and at-rest means no footprint at all.
            (dir?.parentFile ?: rootDir)?.delete()
            dir = null
            if (activeRequestCache === this) activeRequestCache = null
        }
    }

    /**
     * TASK-1363: the dir THIS call uses. An armed lease answers first: the
     * keyed dir it owns, materialized when this is the request's first
     * chunk, re-keyed (the old dir removed, never served) when the
     * bundle's identity changed under the same lease. Without a lease, or
     * when the bundle answers no identity key, the historical per-call
     * temp dir.
     */
    private fun resolveCacheDir(context: Context, modelPath: String, lease: RunnerRequestCache?): File {
        if (lease != null) {
            val key = cacheKeyFor(modelPath) ?: return perCallCacheDir(context)
            val current = lease.dir
            if (current != null && current.name == key) return current
            current?.deleteRecursively()
            val dir = File(File(context.cacheDir, CACHE_ROOT), key)
            // TASK-1363 round 2: a lease never inherits content it did not
            // write. A process death mid-chunk can leave a keyed dir at the
            // SAME path this request's first chunk resolves (same bundle,
            // same identity), and adopting it would hand the runner a
            // half-written artifact, the exact case the failed-call wipe
            // (TASK-1339 review F3) exists to prevent. The removal here plus
            // execute()'s mkdirs recreate the child, which refreshes the
            // root's mtime and keeps the startup sweep's grace premise true;
            // chunks 2..N return through the reuse branch above and delete
            // nothing.
            dir.deleteRecursively()
            // Code review round 2: a PARTIALLY unremovable orphan (a
            // read-only entry, a full disk) must not be adopted either, and
            // its survival would leave the root's mtime stale, reopening
            // the sweep race: fall back to the per-call temp and let the
            // next chunk retry the materialization (a cache concern never
            // fails the request).
            if (dir.exists()) {
                return perCallCacheDir(context)
            }
            lease.dir = dir
            lease.rootDir = dir.parentFile
            return dir
        }
        return perCallCacheDir(context)
    }

    /**
     * TASK-1339 round 2: the compile-cache identity key, the bundle
     * parent's ABSOLUTE PATH (sanitized: a bare dir NAME is not an
     * identity across entries) plus the bundle FILE's length and
     * lastModified. A revision update or a delete-and-re-download rewrites
     * the bytes under the SAME path, and serving a foreign binary's
     * compile cache is the worst case, silent wrong text or a crash,
     * invisible to the wipe-on-failure when the runner still exits 0.
     * TASK-1363: the key no longer selects among persistent dirs (none
     * survive a request); it names the ONE dir the request's lease owns,
     * and a mid-request rewrite still re-keys it. Null when the model
     * path answers no parent or is not a regular file: length() and
     * lastModified() answer 0 for a missing file, and a 0x0 identity
     * would collide across bundles.
     */
    private fun cacheKeyFor(modelPath: String): String? {
        val parentPath = File(modelPath).parentFile?.absolutePath
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val bundle = File(modelPath)
        if (!bundle.isFile) return null
        return parentPath.replace(PATH_KEY_SANITIZE, "_") +
            "__" + bundle.length() + "x" + bundle.lastModified()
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

        /** TASK-1339 AC#2: the compile-cache root under cacheDir. */
        private const val CACHE_ROOT = "omni_runner_cache"

        /**
         * TASK-1363: the startup sweep's grace. A root written inside this
         * window may belong to a request that started seconds after process
         * birth (share/Tasker auto-start); sweeping it mid-compile would
         * fail the chunk. The leftover then waits for the next start.
         */
        private const val ORPHAN_SWEEP_GRACE_MS = 60_000L

        /** TASK-1339 round 2: the path sanitization for the identity key (hoisted: recomputed per chunk). */
        private val PATH_KEY_SANITIZE = Regex("[^A-Za-z0-9._-]")

        /**
         * TASK-1363 AC#2: the startup sweep for compile caches orphaned by
         * a process death (the request scope's close never ran). Removes
         * the WHOLE [CACHE_ROOT]: the root holds nothing but request-scoped
         * caches, so no key matching happens here, and none is wanted: a
         * sanitized path can PREFIX another's, the reason the old per-birth
         * sweep needed its digit guard. Called from
         * BridgeApplication.onCreate, which precedes every component that
         * could start a transcription. Code-review guard (TASK-1363): a
         * root whose mtime sits inside [ORPHAN_SWEEP_GRACE_MS] may belong
         * to a request this process just started, so the sweep skips it
         * and leaves it to the next start. The premise is kept real by
         * resolveCacheDir's round-2 rule (a lease never inherits content
         * it did not write): the first materialization removes any
         * pre-existing dir at the key and execute()'s mkdirs recreates it,
         * both refreshing the root's mtime; mkdirs alone on an existing
         * child would not. The window that REMAINS, declared not closed:
         * a sweep already past the grace check when a request creates its
         * dir can still race it, bounded by the per-spawn mkdirs to a
         * recompile.
         *
         * No internal runCatching: the caller (BridgeApplication) owns the
         * containment, and a swallowed failure there would turn its Log.w
         * into a dead branch.
         */
        fun sweepOrphanedCaches(cacheDir: File, nowMs: Long = System.currentTimeMillis()) {
            val root = File(cacheDir, CACHE_ROOT)
            if (root.lastModified() + ORPHAN_SWEEP_GRACE_MS > nowMs) return
            root.deleteRecursively()
        }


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
