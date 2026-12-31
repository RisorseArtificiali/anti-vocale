package com.antivocale.app.data.download

import com.antivocale.app.data.catalog.CatalogFile
import com.antivocale.app.data.catalog.CatalogGunzipTarget
import com.antivocale.app.data.catalog.CatalogVariant
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/**
 * TASK-1409: the ONE owner of the gz install contract (TinyASR ships
 * .tzf.gz/.onnx.gz/.bin.gz; the engine loads the UNCOMPRESSED files).
 *
 * Two jobs:
 *  - the usable-file vocabulary: a variant whose files declare gunzip
 *    targets is complete when the UNCOMPRESSED names exist (the gz
 *    bytes are the download's concern), so every validity check
 *    ([requiredFileNames]) and the load gate speak this one list;
 *  - the installer: streaming decompression into a dot-prefixed temp
 *    file, then the pinned SIZE and SHA-256 of the UNCOMPRESSED bytes,
 *    then an atomic rename. The two gates are the point: a truncated gz
 *    that decompresses cleanly and a gz whose unpacked bytes are
 *    damaged-but-loadable both die HERE, before a native loader that
 *    would answer wrong text with no error (the TASK-1408 spike's
 *    measured case: one damaged pack decoded a third of the text).
 *
 * Pure java.io (no Android types) so the failure modes are
 * JVM-testable; the downloader and the bundle restore wrap the throw in
 * their own error reporting.
 *
 * RE-PIN CONSTRAINT (review note): an unpacked target ending .onnx also
 * passes the shared structural checks (the ONNX leading byte 0x08):
 * a future re-pin of silero_vad.onnx.gz must keep a payload that leads
 * with ir_version, or every hash-perfect download fails the structural
 * pass and the dir is deleted (the current pinned artifact leads with
 * 0x08, verified against the real bytes).
 */
object CatalogGunzip {

    /**
     * The unpack ceiling refused: the ARCHIVES are already downloaded and
     * hash-verified when this fires, so the caller must NOT delete the
     * dir (the TASK-482 unreadable convention): the next attempt skips
     * the re-download and goes straight to the unpack.
     */
    class InsufficientStorage(detail: String) : IllegalStateException(detail)

    private const val BUFFER_BYTES = 64 * 1024

    /** The file names a gunzip-bearing variant needs on disk to be USABLE. */
    fun requiredFileNames(variant: CatalogVariant): List<String> =
        variant.files.map { it.gunzip?.name ?: it.name }

    /** The variant's gunzip-declared (gz, target) pairs. */
    fun targets(variant: CatalogVariant): List<Pair<CatalogFile, CatalogGunzipTarget>> =
        variant.files.mapNotNull { f -> f.gunzip?.let { f to it } }

    /**
     * Installs every missing or stale target of [variant] inside [dir].
     * A target whose bytes already match its pin is skipped (the
     * re-download path lands here with the gz set complete). Throws
     * [IllegalStateException] on any failure, naming the file and the
     * reason; the caller owns the dir cleanup and the error surface.
     */
    fun install(dir: File, variant: CatalogVariant) {
        val pending = targets(variant).filterNot { (gz, target) ->
            targetMatches(File(dir, target.name), target) && File(dir, gz.name).isFile
        }
        if (pending.isEmpty()) return
        val needed = pending.sumOf { (_, t) -> t.sizeBytes }
        val usable = dir.usableSpace
        if (usable < needed) {
            throw InsufficientStorage(
                "insufficient storage to unpack ${variant.dirName}: need ${needed / (1024L * 1024L)}MB, " +
                    "have ${usable / (1024L * 1024L)}MB (the downloaded archives were kept)")
        }
        for ((gz, target) in pending) {
            installOne(File(dir, gz.name), File(dir, target.name), target)
        }
    }

    private fun targetMatches(target: File, pin: CatalogGunzipTarget): Boolean =
        target.isFile && target.length() == pin.sizeBytes &&
            HashVerifier.sha256(target).equals(pin.sha256, ignoreCase = true)

    private fun installOne(gz: File, target: File, pin: CatalogGunzipTarget) {
        if (!gz.isFile) {
            throw IllegalStateException("gunzip source missing: ${gz.name}")
        }
        // Dot-prefixed with a .tmp tail: never collides with a catalog
        // name and never matches the structural pass's checked extensions.
        val tmp = File(target.parentFile, ".${target.name}.tmp")
        try {
            GZIPInputStream(BufferedInputStream(FileInputStream(gz), BUFFER_BYTES), BUFFER_BYTES)
                .use { input ->
                    BufferedOutputStream(FileOutputStream(tmp), BUFFER_BYTES).use { output ->
                        input.copyTo(output, BUFFER_BYTES)
                    }
                }
            // Gate 1: the pinned size. A truncated stream that ends
            // cleanly past Java's gzip trailer leniency still lands short.
            if (tmp.length() != pin.sizeBytes) {
                throw IllegalStateException(
                    "gunzip of ${gz.name} produced ${tmp.length()}B, pinned ${pin.sizeBytes}B: " +
                        "truncated or damaged archive")
            }
            // Gate 2: the pinned sha256 of the UNCOMPRESSED bytes.
            val sha = HashVerifier.sha256(tmp)
            if (!sha.equals(pin.sha256, ignoreCase = true)) {
                throw IllegalStateException(
                    "gunzip of ${gz.name} produced wrong bytes (sha ${sha.take(12)}..., " +
                        "pinned ${pin.sha256.take(12)}...)")
            }
            if (!tmp.renameTo(target)) {
                throw IllegalStateException("cannot move ${tmp.name} onto ${target.name}")
            }
        } catch (e: ZipException) {
            throw IllegalStateException("gunzip of ${gz.name} failed: ${e.message}", e)
        } catch (e: EOFException) {
            throw IllegalStateException("gunzip of ${gz.name} ended mid-stream: ${e.message}", e)
        } finally {
            tmp.delete()
        }
    }
}
