package com.antivocale.app.data.download

import android.content.Context
import android.util.Log
import com.antivocale.app.data.HfUrls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Generic downloader for sherpa-onnx models from HuggingFace.
 *
 * All sherpa-onnx backends (Whisper, Qwen3-ASR, etc.) share the same download
 * algorithm — only the model metadata differs. This class captures the shared
 * logic; each backend provides a [SherpaOnnxModelConfig] that specifies its
 * variants, file lists, sizes, and validation.
 *
 * Usage: Create a thin facade object that holds a [SherpaOnnxModelConfig] and
 * delegates every public method to an instance of this class.
 */
class SherpaOnnxModelDownloader<V>(
    private val config: SherpaOnnxModelConfig<V>
) {

    private val cancelFlags = ConcurrentHashMap<V, Boolean>()

    fun getModelDirName(variant: V): String = config.modelDirNames[variant] ?: ""

    fun detectPartialDownload(context: Context, variant: V): DownloadState.PartiallyDownloaded? {
        val modelDirName = config.modelDirNames[variant] ?: return null
        val modelDir = File(config.modelStorageDir(context), modelDirName)
        if (!modelDir.exists() || !modelDir.isDirectory) return null
        if (config.isValidModel(modelDir)) return null

        val files = config.hfFileNames[variant] ?: return null
        var totalDownloaded = 0L
        var totalExpected = 0L
        var hasPartialFiles = false

        for (fileName in files) {
            val file = File(modelDir, fileName)
            val storedSize = ResumeDownloadHelper.sidecarBytes(file)

            if (file.exists() && file.length() > 0) {
                hasPartialFiles = true
                totalDownloaded += file.length()
                if (storedSize != null) totalExpected += storedSize
            }
        }

        if (!hasPartialFiles) return null

        val estimatedSizeMB = config.estimatedSizeMB(variant)
        val estimatedBytes = estimatedSizeMB * 1024 * 1024
        val totalBytes = if (totalExpected > 0) totalExpected else estimatedBytes
        val progressPercent = ((totalDownloaded.toFloat() / totalBytes) * 100).toInt().coerceIn(0, 99)

        return DownloadState.PartiallyDownloaded(
            bytesDownloaded = totalDownloaded,
            totalBytes = totalBytes,
            progressPercent = progressPercent
        )
    }

    /** No sherpa-onnx models use tar.bz2 extraction — all are individual files. */
    fun needsExtraction(context: Context, variant: V): Boolean = false

    fun clearPartialDownload(context: Context, variant: V): Boolean {
        val modelDirName = config.modelDirNames[variant] ?: return false
        val modelDir = File(config.modelStorageDir(context), modelDirName)
        deleteUpdateTwinsOf(context, modelDir)
        if (!modelDir.exists()) return true
        val deleted = modelDir.deleteRecursively()
        if (!deleted || modelDir.exists()) {
            Log.w(config.tag, "clearPartialDownload: deleteRecursively failed for ${modelDir.absolutePath}")
            modelDir.walkBottomUp().forEach { it.delete() }
        }
        return !modelDir.exists()
    }

    /**
     * TASK-1351 (condition a): every dir-deleting lane's twin consumption,
     * folded HERE so UI, SPI and future callers inherit it structurally: a
     * deleted variant takes its update twins with it, or the startup
     * recovery would RESTORE the -old twin onto a dir the user just
     * deleted. Runs even when the live dir was already absent (a crash
     * window can leave ONLY the twins), and when twins WERE consumed the
     * dir's acceptance rows go with them (code-review F4: a row whose
     * bytes just left the disk would hide the update re-offer from the
     * probe baseline after a re-download).
     */
    private fun deleteUpdateTwinsOf(context: Context, modelDir: File) {
        // An update RUNNING in this process owns its twins (they are the
        // rollback's bytes): leave them to it even when a lane without the
        // UI's transfer refusal (the debug SPI) reaches this arm.
        if (RevisionUpdateRunner.isActiveFor(modelDir.name)) return
        if (!UpdateDirNames.hasTwin(modelDir)) return
        UpdateDirNames.deleteTwinsOf(modelDir)
        RevisionAcceptanceStore.init(context.filesDir)
        RevisionAcceptanceStore.removeAllFor(modelDir.name)
    }

    suspend fun downloadModel(
        context: Context,
        variant: V,
        onProgress: (Float) -> Unit = {},
        onStateChange: (DownloadState) -> Unit = {},
        /**
         * Authorization header for gated repos ("Bearer ..."): known at
         * downloadModel time, not at config-construction time (the
         * per-download token pre-flight). Null (the default) downloads
         * anonymously.
         */
        authHeader: String? = null,
    ): Result<File> = withContext(Dispatchers.IO) {
        cancelFlags[variant] = false
        try {

        val targetDir = config.modelStorageDir(context)
        val modelDirName = config.modelDirNames[variant] ?: return@withContext Result.failure(
            IllegalArgumentException("Unknown variant: $variant")
        )
        val modelDir = File(targetDir, modelDirName)

        // TASK-1351 (condition a): a live dir may never be REBUILT while an
        // update twin sits beside it. Crash leftovers settle here through
        // the recovery's own arm (the startup sweep's semantics, run
        // inline); an update RUNNING in this process fails closed - the
        // re-download retries after it finishes.
        RevisionAcceptanceStore.init(context.filesDir)
        if (!RevisionUpdateRecovery.settle(modelDir)) {
            val errorMsg = "A revision update of this model is in flight. " +
                "Retry the download after it finishes."
            Log.e(config.tag, errorMsg)
            onStateChange(DownloadState.Error(errorMsg))
            return@withContext Result.failure(Exception(errorMsg))
        }

        if (isModelDownloaded(context, variant)) {
            Log.i(config.tag, "Model already downloaded: ${modelDir.absolutePath}")
            onStateChange(DownloadState.Complete(modelDir))
            return@withContext Result.success(modelDir)
        }

        val files = config.hfFileNames[variant]
            ?: return@withContext Result.failure(IllegalArgumentException("No URLs for variant: $variant"))

        val estimatedSizeMB = config.estimatedSizeMB(variant)
        val estimatedBytes = estimatedSizeMB * 1024 * 1024
        val requiredBytes = (estimatedBytes * 1.1).toLong()
        val availableBytes = context.filesDir.usableSpace
        if (availableBytes < requiredBytes) {
            val errorMsg = "Insufficient storage. Need ~${estimatedSizeMB}MB, have ${availableBytes / (1024 * 1024)}MB available."
            val error = Exception(errorMsg)
            Log.e(config.tag, errorMsg)
            onStateChange(DownloadState.Error(errorMsg, error))
            return@withContext Result.failure(error)
        }

        if (!modelDir.exists()) modelDir.mkdirs()

        val perFileBytes = ConcurrentHashMap<String, Long>()

        // Phase 1: Identify already-complete files
        val filesToDownload = mutableListOf<String>()
        for (fileName in files) {
            val targetFile = File(modelDir, fileName)
            val storedTotal = ResumeDownloadHelper.sidecarBytes(targetFile)
            if (targetFile.exists() && storedTotal != null && targetFile.length() >= storedTotal) {
                Log.i(config.tag, "File already complete, skipping: $fileName")
                perFileBytes[fileName] = targetFile.length()
            } else {
                filesToDownload.add(fileName)
            }
        }

        if (perFileBytes.isNotEmpty()) {
            val totalSoFar = perFileBytes.values.sum()
            onProgress((totalSoFar.toFloat() / estimatedBytes).coerceIn(0f, 1f))
        }

        // Phase 2: Download remaining files in parallel
        if (filesToDownload.isNotEmpty()) {
            val totalSoFar = perFileBytes.values.sum()
            val progress = (totalSoFar.toFloat() / estimatedBytes).coerceIn(0f, 1f)
            onStateChange(DownloadState.Downloading(
                bytesDownloaded = totalSoFar,
                totalBytes = estimatedBytes,
                progressPercent = progress * 100f
            ))
            if (cancelFlags[variant] == true) {
                onStateChange(DownloadState.Cancelled("User cancelled"))
                return@withContext Result.failure(Exception("Download cancelled"))
            }

            try {
                coroutineScope {
                    filesToDownload.map { fileName ->
                        async(Dispatchers.IO) {
                            if (cancelFlags[variant] == true) return@async

                            val targetFile = File(modelDir, fileName)
                            if (config.ensureParentDirs) {
                                targetFile.parentFile?.mkdirs()
                            }

                            Log.i(config.tag, "Downloading: $fileName")

                            val downloadConfig = DownloadConfig(
                                // TASK-1409: a url-kind source (pinned-revision
                                // template) resolves its own URLs; the repo
                                // grammar stays the default.
                                url = config.urlForFile?.invoke(fileName)
                                    ?: HfUrls.fileUrl(config.hfRepoNames[variant] ?: "pantinor/$modelDirName", fileName),
                                tempFile = targetFile,
                                targetFile = targetFile,
                                estimatedSizeBytes = 0L,
                                connectTimeoutMs = 60_000,
                                readTimeoutMs = 120_000,
                                isCancelled = { cancelFlags[variant] == true },
                                authHeader = authHeader
                            )

                            // TASK-986: primary URL then, when the channel
                            // carries a fallbackUrl for this file, the mirror
                            // (the 404 arm: upstream DISAPPEARED the file).
                            // One shared progress/state pair so the two
                            // attempts cannot diverge (review round).
                            PinOverrides.onDemand { PinOverrides.bundled(context) }
                            val urls = buildList {
                                add(downloadConfig.url)
                                PinOverrides.fallbackFor(modelDirName, fileName)
                                    ?.let { add(it) }
                            }
                            var lastFailure: Throwable? = null
                            for (url in urls) {
                                val result = downloadWithRetry(
                                    config = downloadConfig.copy(url = url),
                                    tag = config.tag,
                                    onProgress = { _, _, _ ->
                                        val totalSoFar = perFileBytes.values.sum()
                                        val progress = (totalSoFar.toFloat() / estimatedBytes).coerceIn(0f, 1f)
                                        onProgress(progress)
                                        onStateChange(DownloadState.Downloading(
                                            bytesDownloaded = totalSoFar,
                                            totalBytes = estimatedBytes,
                                            progressPercent = progress * 100f
                                        ))
                                    },
                                    onStateChange = { state ->
                                        if (state is DownloadState.Downloading) {
                                            perFileBytes[fileName] = state.bytesDownloaded
                                        }
                                    }
                                )
                                if (result.isSuccess) {
                                    lastFailure = null
                                    perFileBytes[fileName] = result.getOrThrow().length()
                                    break
                                }
                                lastFailure = result.exceptionOrNull()
                            }
                            lastFailure?.let { throw it }
                            val totalSoFar = perFileBytes.values.sum()
                            onProgress((totalSoFar.toFloat() / estimatedBytes).coerceIn(0f, 1f))
                        }
                    }.awaitAll()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (cancelFlags[variant] == true) {
                    onStateChange(DownloadState.Cancelled("User cancelled"))
                    return@withContext Result.failure(Exception("Download cancelled"))
                }
                onStateChange(DownloadState.Error(e.message ?: "Download failed", e))
                return@withContext Result.failure(e)
            }
        }

        // Verify SHA256 integrity if hashes are available. TASK-986: a
        // mismatch consults the pin-override channel (lazy fetch once) -
        // if the project has verified and published the CURRENT upstream
        // bytes, the heal is accepted and persisted locally, so GH #187
        // class drift no longer breaks fresh downloads until a release.
        // Anything the channel does not cover fails exactly as before.
        val hashes = config.expectedSha256[variant]
        if (hashes != null && hashes.isNotEmpty()) {
            PinOverrides.onDemand { PinOverrides.bundled(context) }
            PinHeals.init(context.filesDir)
            RevisionAcceptanceStore.init(context.filesDir)
            val failed = HashVerifier.verifyDirectory(modelDir, hashes)
            if (failed.isNotEmpty()) {
                val accepted = mutableListOf<String>()
                val rejected = mutableListOf<String>()
                for (fileName in failed) {
                    val actual = runCatching {
                        HashVerifier.sha256(File(modelDir, fileName))
                    }.getOrNull()
                    if (actual != null && PinOverrides.verdictFor(modelDirName, fileName, actual)) {
                        PinHeals.recordHeal(modelDirName, fileName, actual)
                        accepted += fileName
                        Log.i(config.tag, "PIN-OVERRIDE: $fileName accepted via project override " +
                            "(sha ${actual.take(12)}...); record a catalog re-pin in the next release")
                    } else if (actual != null && RevisionAcceptanceStore.accepted(modelDirName, fileName)
                            .any { it.equals(actual, ignoreCase = true) }) {
                        // TASK-1226 slice 3: a hash this device accepted
                        // through the update flow passes exactly like a
                        // project override, so deleting and re-downloading
                        // after an accepted update does not reopen the
                        // TASK-1222 self-delete class. No PinHeals row is
                        // recorded: the acceptance store IS the persisted
                        // memory of this sha, and a heal row would claim
                        // override-channel provenance (decision D14).
                        accepted += fileName
                        Log.i(config.tag, "REVISION-UPDATE: $fileName matches the accepted " +
                            "revision (sha ${actual.take(12)}...)")
                    } else {
                        rejected += fileName
                    }
                }
                if (rejected.isNotEmpty()) {
                    val errorMsg = "SHA256 verification failed for: ${rejected.joinToString()}. Files may be corrupted."
                    Log.e(config.tag, errorMsg)
                    onStateChange(DownloadState.Error(errorMsg))
                    modelDir.deleteRecursively()
                    return@withContext Result.failure(Exception(errorMsg))
                }
            }
        }

        // TASK-1409: the gz install (TinyASR): streaming decompression of
        // every gunzip-declared file into its pinned uncompressed target,
        // AFTER the gz pins verified and BEFORE the structural and
        // completeness passes (both speak the uncompressed vocabulary for
        // these entries). A failure is the hash-mismatch class: the error
        // state, the dir cleanup and the failed result.
        if (config.install != null) {
            try {
                config.install.invoke(modelDir)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: CatalogGunzip.InsufficientStorage) {
                // The unpack ceiling: the archives are downloaded and
                // hash-verified, so the dir is KEPT (the TASK-482
                // unreadable convention); the next attempt skips the
                // re-download and goes straight to the unpack.
                val errorMsg = "Install failed: ${e.message}"
                Log.e(config.tag, errorMsg)
                onStateChange(DownloadState.Error(errorMsg, e))
                return@withContext Result.failure(e)
            } catch (e: Exception) {
                val errorMsg = "Install failed: ${e.message}"
                Log.e(config.tag, errorMsg)
                onStateChange(DownloadState.Error(errorMsg, e))
                modelDir.deleteRecursively()
                return@withContext Result.failure(e)
            }
        }

        // TASK-305: structural validation for variants WITHOUT sha256 pins (most of
        // the catalog): truncated/corrupt files die here with an actionable message
        // instead of surfacing as an opaque native model-format error later.
        // TASK-482 review: a READ failure (listFiles null, EIO on FUSE) must
        // NOT delete the directory: that would destroy a fully downloaded
        // multi-hundred-MB model over a transient hiccup. Only content
        // findings delete; an unreadable dir stays for the next attempt.
        val integrityFindings = DownloadedModelIntegrity.validate(modelDir)
        if (integrityFindings.isNotEmpty()) {
            val unreadable = integrityFindings.any { it.unreadable }
            // TASK-482 review: the unreadable arm is NOT corruption and the
            // dir is deliberately kept; the message must say what happened
            // (the importer's twin path words it the same way).
            val errorMsg = if (unreadable)
                "Integrity check could not read the downloaded files (nothing was deleted; a retry may succeed): " +
                    integrityFindings.details()
            else
                "Downloaded model is incomplete or corrupt: " +
                    integrityFindings.details()
            Log.e(config.tag, errorMsg)
            onStateChange(DownloadState.Error(errorMsg))
            if (!unreadable) {
                modelDir.deleteRecursively()
            }
            return@withContext Result.failure(Exception(errorMsg))
        }

        if (!config.isValidModel(modelDir)) {
            val errorMsg = "Missing files after download in ${modelDir.absolutePath}"
            onStateChange(DownloadState.Error(errorMsg))
            return@withContext Result.failure(Exception(errorMsg))
        }

        Log.i(config.tag, "Model ready: ${modelDir.absolutePath}")
        onStateChange(DownloadState.Complete(modelDir))
        Result.success(modelDir)
        } finally {
            cancelFlags.remove(variant)
        }
    }

    fun cancel(variant: V) {
        cancelFlags[variant] = true
        Log.i(config.tag, "Download cancellation requested for variant: $variant")
    }

    fun cancel() {
        cancelFlags.keys.forEach { cancelFlags[it] = true }
        Log.i(config.tag, "Download cancellation requested for all variants")
    }

    fun isModelDownloaded(context: Context, variant: V): Boolean {
        val modelDirName = config.modelDirNames[variant] ?: return false
        val modelDir = File(config.modelStorageDir(context), modelDirName)
        return config.isValidModel(modelDir)
    }

    fun getModelPath(context: Context, variant: V): String? {
        val modelDirName = config.modelDirNames[variant] ?: return null
        val modelDir = File(config.modelStorageDir(context), modelDirName)
        return if (config.isValidModel(modelDir)) modelDir.absolutePath else null
    }

    fun getEstimatedSizeMB(variant: V): Long = config.estimatedSizeMB(variant)

    fun deleteModel(context: Context, variant: V): Boolean {
        val modelDirName = config.modelDirNames[variant] ?: return false
        val modelDir = File(config.modelStorageDir(context), modelDirName)
        deleteUpdateTwinsOf(context, modelDir)
        if (!modelDir.exists()) return true

        return try {
            modelDir.deleteRecursively()
            Log.i(config.tag, "Model deleted: ${modelDir.absolutePath}")
            true
        } catch (e: Exception) {
            Log.e(config.tag, "Failed to delete model", e)
            false
        }
    }
}

/**
 * Configuration that captures all model-specific behavior for a sherpa-onnx backend.
 *
 * @param V The variant key type (e.g. a catalog variant name)
 * @param tag Logcat tag for this backend
 * @param modelDirNames Map from variant to HuggingFace repo / directory name
 * @param hfFileNames Map from variant to list of files to download
 * @param estimatedSizeMB Returns estimated download size in MB for a variant
 * @param modelStorageDir Returns the base storage directory for this backend
 * @param isValidModel Returns true if the model directory contains all required files
 * @param ensureParentDirs If true, creates parent directories for each file (e.g. tokenizer/)
 * @param expectedSha256 Map from variant to (filename → expected SHA256 hash). Empty by default.
 */
data class SherpaOnnxModelConfig<V>(
    val tag: String,
    val modelDirNames: Map<V, String>,
    val hfFileNames: Map<V, List<String>>,
    val estimatedSizeMB: (V) -> Long,
    val modelStorageDir: (Context) -> File,
    val isValidModel: (File) -> Boolean,
    val ensureParentDirs: Boolean = false,
    val expectedSha256: Map<V, Map<String, String>> = emptyMap(),
    /** Full "owner/repo" overrides for variants that don't live under the default "pantinor/" namespace. */
    val hfRepoNames: Map<V, String> = emptyMap(),
    /**
     * TASK-1409: per-file URL resolver for url-kind catalog sources (a
     * pinned-revision template). Null keeps the HuggingFace repo grammar
     * every existing entry uses.
     */
    val urlForFile: ((fileName: String) -> String)? = null,
    /**
     * TASK-1409: post-verification install hook (the gz unpack) for
     * variants that declare gunzip targets; runs on IO inside the
     * download's critical section and throws on failure.
     */
    val install: (suspend (File) -> Unit)? = null,
)
