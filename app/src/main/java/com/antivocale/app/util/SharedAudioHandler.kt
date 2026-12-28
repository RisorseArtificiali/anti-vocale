package com.antivocale.app.util

import android.content.Context
import android.content.Intent
import android.provider.OpenableColumns
import com.antivocale.app.R
import com.antivocale.app.audio.AudioDurationPolicy
import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.audio.MemoryReadings
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Utility for handling shared audio files from other apps.
 *
 * Converts content:// URIs to local file paths by copying
 * the content to app-private storage.
 */
object SharedAudioHandler {

    const val TAG = "SharedAudioHandler"

    /** Video containers treated as audio input (audio track extracted, no visual analysis).
     *  Public so the Logs tab can mark entries whose source was a video file. */
    val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "mkv", "webm", "mov", "3g2", "3gp")

    /** TASK-677 (GH #92 import half): subtitle files the share flow imports
     *  as the transcript instead of decoding audio. */
    val SUBTITLE_EXTENSIONS = setOf("srt", "vtt")

    /** True if [path] is a video container (the audio track is extracted from it
     *  at decode time). Used by the Logs tab to badge video-sourced transcriptions. */
    fun isVideoFile(path: String?): Boolean {
        val ext = path?.substringAfterLast('.')?.lowercase() ?: return false
        return ext in VIDEO_EXTENSIONS
    }

    /** TASK-677: True if [path] is a subtitle file the share flow imports as
     *  the transcript (cues preserved, ASR skipped). */
    fun isSubtitleFile(path: String?): Boolean {
        val ext = path?.substringAfterLast('.')?.lowercase() ?: return false
        return ext in SUBTITLE_EXTENSIONS
    }

    // Directory name for shared audio files
    private const val SHARED_AUDIO_DIR = "shared_audio"

    // MimeTypeMap's (and careless senders') generic-binary answer: not a
    // format signal, so extension resolution treats it as unresolved.
    private const val GENERIC_BINARY_EXTENSION = "bin"

    /**
     * Result of copying a shared audio URI into app storage. Non-Success variants
     * let the share flow show a specific, user-facing message instead of a generic
     * "failed". The specific cause of each failure is logged by [copyToAppStorage]
     * at Log.e, so these variants carry only what the caller needs for the toast.
     *
     * GH #18: there is no format-rejection variant any more. The copy accepts
     * every file; whether a container is decodable is decided later, by
     * MediaExtractor/MediaCodec in AudioPreprocessor, whose typed errors reach
     * the user through PreprocessingErrorMessages.
     */
    sealed class CopyResult {
        data class Success(val path: String) : CopyResult()
        /** The content could not be read (permission, I/O, empty stream). */
        object Unreadable : CopyResult()
        /** Target storage cannot hold the source plus margin (TASK-432 pre-copy gate). */
        data class OutOfSpace(val neededMb: Int) : CopyResult()
        /** TASK-1129: the pre-copy duration gate caught what the decode
         *  path's whole-file ceiling would refuse after staging; carries the
         *  same ceiling the post-copy refusal reports. */
        data class DurationTooLong(
            val ceilingSeconds: Long,
            /** True when the probed duration exceeded even the HEAP-ONLY
             *  whole-file bound ([AudioDurationPolicy.heapOnlyCeilingSeconds],
             *  a per-device constant): no memory recovery can admit the
             *  file, so the refusal is terminal. False means the duration
             *  sat between the RAM-derived ceiling and that stable bound:
             *  the refusal frees with memory pressure and callers must
             *  retry it. A producer-stamped PROVENANCE fact (the probe
             *  knows both bounds at refusal time), never a value the
             *  consumers re-derive: the TASK-1130 value-equality rule it
             *  replaces fired only on a ~5.7GB heap, so no real device
             *  ever saw a terminal duration refusal and every one of them
             *  retried forever under a non-streaming backend. */
            val exceedsStableCeiling: Boolean,
        ) : CopyResult()
        /** TASK-1129: metadata-less container over the decode path's byte
         *  bound, caught before staging. */
        object FileTooLarge : CopyResult()

        /**
         * TASK-1130: the ONE owner of which refusals are permanent. The
         * 2GiB-class byte bound and a duration stamped
         * [DurationTooLong.exceedsStableCeiling] are POLICY: the same
         * bytes are refused on every later attempt, so the caller may
         * stamp never-again or consume the note. A duration refused only
         * by the RAM-derived ceiling (or with an unreadable heap, which
         * cannot be classified) frees with memory pressure: it is NOT
         * here, and callers must retry it instead.
         */
        val isTerminalPolicyRefusal: Boolean
            get() = this is DurationTooLong && exceedsStableCeiling ||
                this is FileTooLarge

        /**
         * The localized user message for this outcome (TASK-500): one
         * definition for every caller - the share receiver's toasts and the
         * History browse FAB's snackbar - so the wording and the
         * extension-sanitizing guard cannot drift between them.
         */
        fun userMessage(context: Context): String = when (this) {
            is Success -> error("Success carries no error message")
            Unreadable -> context.getString(R.string.failed_to_process_audio)
            is OutOfSpace -> context.getString(R.string.error_storage_full, neededMb)
            is DurationTooLong ->
                context.getString(R.string.error_audio_too_long_whole_file, ceilingSeconds / 60)
            FileTooLarge -> context.getString(R.string.error_file_too_large)
        }
    }

    /** Bytes the target storage must hold for a source of [neededBytes]: source plus margin (10% + 32MB). */
    internal fun requiredBytes(neededBytes: Long): Long =
        neededBytes + neededBytes / 10L + 32L * 1024 * 1024L

    /** True when the target storage can hold the source plus margin. */
    internal fun hasFreeSpace(availableBytes: Long, neededBytes: Long): Boolean =
        availableBytes >= requiredBytes(neededBytes)

    internal fun neededMb(neededBytes: Long): Int =
        (requiredBytes(neededBytes) / (1024L * 1024L)).toInt()

    /**
     * Copies a content:// URI to app-private storage.
     *
     * @param context Application context
     * @param uri Content URI from share intent
     * @param mimeType Optional MIME type (if already known from intent)
     * @param outputName Optional fixed file name for the local copy (the
     *   TASK-271 SAF tree-grant resolve route: the note's own name, so a
     *   second tap on the same offer reuses the copy). When set, extension
     *   resolution is skipped: the caller owns the name.
     * @param preCopyGate TASK-1129: when the request's backend cannot stream,
     *   the SAF URI's duration metadata is probed BEFORE the staging copy and
     *   refuses early exactly what the decode path would refuse after it (a
     *   readable duration above the whole-file ceiling; a metadata-less
     *   container over the byte bound). Every other outcome, including any
     *   probe failure, fails toward the copy; null skips the probe entirely.
     * @return [CopyResult]; [CopyResult.Success] yields the local path, the others
     *   describe the specific failure for a clear user-facing message.
     */
    /**
     * TASK-1195: whether [name] matches the RANDOM-arm staging shape this
     * object generates below ("shared_<millis>_<8hex>", with or without an
     * extension). One owner for the shape: ExportFileNamer.realSourceName
     * rejects these as app-generated (never a source display name), so a
     * generator tweak cannot leave the detector silently stale.
     */
    internal fun isStagedCopyName(name: String): Boolean =
        STAGED_COPY_NAME.matches(name)

    private val STAGED_COPY_NAME = Regex("^shared_[0-9]+_[0-9a-f]{8}(\\.[^.]+)?$")

    fun copyToAppStorage(
        context: Context,
        uri: Uri,
        mimeType: String? = null,
        outputName: String? = null,
        preCopyGate: PreCopyDurationGate? = null,
    ): CopyResult = copyToAppStorage(context, uri, mimeType, outputName, preCopyGate) {
        probeUriDuration(context, it)
    }

    /** The JVM-testable form: [durationProbe] stands in for the extractor
     *  open so every probe outcome is drivable without a container. */
    internal fun copyToAppStorage(
        context: Context,
        uri: Uri,
        mimeType: String?,
        outputName: String?,
        preCopyGate: PreCopyDurationGate?,
        durationProbe: (Uri) -> UriDurationProbe,
    ): CopyResult {
        Log.d(TAG, "copyToAppStorage: URI=$uri, MIME=$mimeType")

        if (outputName != null) {
            return copyNamed(context, uri, outputName, preCopyGate, durationProbe)
        }

        return try {
            // Use provided MIME type or resolve from ContentResolver
            val resolvedMimeType = try {
                mimeType ?: context.contentResolver.getType(uri)
            } catch (e: Exception) {
                Log.w(TAG, "Could not resolve MIME for URI: $uri", e)
                null
            }
            Log.d(TAG, "Resolved MIME: $resolvedMimeType")

            // TASK-519 (GH #95): when the sender's URI carries no extension
            // and the MIME type is unhelpful (ACR Phone and other call
            // recorders share via content:// URIs with no extension and
            // application/octet-stream), sniff the magic bytes. The sniffed
            // result flows through the SAME path as a normally-resolved
            // extension; it only names the local copy (and feeds the video
            // badge), never an acceptance decision.
            var extension = resolveExtension(uri, resolvedMimeType)
            if (extension == null) {
                extension = sniffExtension(context, uri)
                if (extension != null) {
                    Log.i(TAG, "Extension resolved by magic-byte sniffing: $extension")
                }
            }
            if (extension == null) {
                // GH #18: no identifier at all (no MIME, no path extension, no
                // sniffable magic). The file is STILL accepted: the copy path
                // no longer gates on format, MediaExtractor validates at decode
                // time. "bin" only names the local file; MediaExtractor sniffs
                // the container itself and never reads the extension.
                Log.i(TAG, "No format identifier for URI: $uri; accepting unvalidated as .$GENERIC_BINARY_EXTENSION")
                extension = GENERIC_BINARY_EXTENSION
            }
            Log.d(TAG, "Extension: $extension")

            // Create output directory if needed
            val outputDir = stagedCopyDir(context).apply {
                if (!exists()) mkdirs()
            }

            // Generate unique filename
            val fileName = "shared_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.$extension"
            val outputFile = File(outputDir, fileName)

            // One copy sequence, shared with the fixed-name arm below.
            performCopy(context, uri, outputFile, preCopyGate, durationProbe)

        } catch (e: SecurityException) {
            Log.e(TAG, "Permission denied for URI: $uri", e)
            CopyResult.Unreadable
        } catch (e: Exception) {
            Log.e(TAG, "Error copying file from URI: $uri", e)
            CopyResult.Unreadable
        }
    }

    /**
     * The fixed-name arm (TASK-271 tree-grant resolve): the SAME copy
     * sequence as the random-name arm, only the name policy differs, plus
     * a copy-to-temp-then-rename so the final name only ever exists
     * complete. A name reused across taps (the resolve route's
     * exists-short-circuit) must never surface a partial file left by an
     * interrupted run, and two near-simultaneous taps on the same offer
     * must not interleave their writes into one file.
     */
    private fun copyNamed(
        context: Context,
        uri: Uri,
        fileName: String,
        preCopyGate: PreCopyDurationGate?,
        durationProbe: (Uri) -> UriDurationProbe,
    ): CopyResult {
        val outputDir = stagedCopyDir(context).apply {
            if (!exists()) mkdirs()
        }
        val outputFile = File(outputDir, fileName)
        val tempFile = File(outputDir, "$fileName.${UUID.randomUUID().toString().take(8)}.part")
        val result = performCopy(context, uri, tempFile, preCopyGate, durationProbe)
        return when {
            result is CopyResult.Success && tempFile.renameTo(outputFile) ->
                CopyResult.Success(outputFile.absolutePath)
            result is CopyResult.Success -> {
                // Same-directory rename failing is a full disk or a stale
                // duplicate; do not leave the temp behind either way.
                tempFile.delete()
                Log.e(TAG, "Could not finalize $fileName")
                CopyResult.Unreadable
            }
            else -> result
        }
    }

    /**
     * TASK-1129: the backend facts the pre-copy duration gate needs. The
     * pair mirrors TranscriptionBackendManager.GateInputs (chunk-cap
     * null-ness plus forced VAD-aligned chunking), so a caller resolves it
     * with the same cold query the long-audio dialog uses; the VAD
     * preference itself is deliberately absent, because it cannot change
     * the refusal (see [backendCannotStream]).
     */
    data class PreCopyDurationGate(
        val forcesVadAlignedChunking: Boolean,
        val maxChunkDurationSeconds: Int?,
    ) {
        /**
         * The orchestrator's canStreamWithoutVad, inverted. Such a backend
         * streams every duration (directly when VAD is off, via the
         * TASK-450 fallback when on), so the whole-file duration gates can
         * never fire for it and the probe refuses nothing.
         */
        val backendCannotStream: Boolean
            get() = forcesVadAlignedChunking || maxChunkDurationSeconds == null
    }

    /** One probe of the SAF URI's duration metadata. */
    internal sealed interface UriDurationProbe {
        data class Duration(val seconds: Double) : UriDurationProbe

        /**
         * The container opened but no audio track reported a positive
         * duration: the metadata-less class the decode path bounds by
         * bytes (including a container with no audio track at all, which
         * getAudioDuration reports as the same 0.0 post-copy).
         */
        object NoDurationMetadata : UriDurationProbe

        /**
         * Review F2: the container carries a text-subtitle track. The
         * cue-import arm never decodes audio, so BOTH refusals stand down
         * (the copy proceeds; if the user declines subtitles, the
         * post-copy decode gates still refuse the audio honestly).
         */
        object SubtitleTrackPresent : UriDurationProbe

        /** The extractor could not open the URI at all. */
        object Unopenable : UriDurationProbe
    }

    /**
     * Review F1/F2: the probe's per-container decision, pure. An opus
     * audio track demotes to the metadata-less class because the
     * extractor's KEY_DURATION is exactly the tag the decode path
     * distrusts for Opus-in-Ogg (GH #91: the granule wins post-copy, and
     * Telegram/WhatsApp voice notes are this container), so an
     * over-reporting tag must not refuse what decode would accept;
     * Matroska-wrapped opus shares the mime, and its tag distrust merely
     * fails toward the copy. A text-subtitle track overrides everything:
     * the subtitle arm imports cues without decoding audio.
     */
    internal fun containerProbe(
        audioMime: String?,
        audioDurationUs: Long,
        hasTextSubtitleTrack: Boolean,
    ): UriDurationProbe = when {
        hasTextSubtitleTrack -> UriDurationProbe.SubtitleTrackPresent
        audioMime == "audio/opus" -> UriDurationProbe.NoDurationMetadata
        audioDurationUs > 0L -> UriDurationProbe.Duration(audioDurationUs / 1_000_000.0)
        else -> UriDurationProbe.NoDurationMetadata
    }

    /**
     * TASK-1129's refusal decision, pure: null means proceed with the copy.
     * Refuses exactly what the decode path would refuse after staging, and
     * only when [PreCopyDurationGate.backendCannotStream]: a readable
     * duration strictly above the whole-file ceiling (the same comparison
     * AudioPreprocessor.validateDuration makes), and a metadata-less
     * container whose provider size exceeds the byte bound
     * AudioPreprocessor.checkUnknownDurationSize applies. A missing size or
     * an unopenable probe proceeds: the post-copy gates still own those.
     *
     * The ceiling is read ONCE, pre-copy (see [performCopy]): under
     * transient memory pressure the probe can refuse a file the decode
     * path would have accepted later. That fail-closed window is the
     * deliberate price of refusing BEFORE the staging copy;
     * re-evaluating after staging would reintroduce the copy the gate
     * exists to prevent. The TASK-1130 stable/volatile split bounds that
     * window instead of widening it: [heapOnlyCeilingSeconds] (the
     * per-device constant bound) stamps the refusal terminal only when
     * the duration exceeds even that, so the pressure-bound refusals the
     * window can produce stay retryable and nothing retries forever.
     */
    internal fun preCopyRefusal(
        gate: PreCopyDurationGate,
        probe: UriDurationProbe,
        providerSizeBytes: Long?,
        wholeFileCeilingSeconds: Long,
        heapOnlyCeilingSeconds: Long?,
    ): CopyResult? {
        if (!gate.backendCannotStream) return null
        return when (probe) {
            is UriDurationProbe.Duration ->
                if (probe.seconds > wholeFileCeilingSeconds) {
                    CopyResult.DurationTooLong(
                        wholeFileCeilingSeconds,
                        exceedsStableCeiling = heapOnlyCeilingSeconds != null &&
                            probe.seconds > heapOnlyCeilingSeconds,
                    )
                } else null
            UriDurationProbe.NoDurationMetadata ->
                if (providerSizeBytes != null &&
                    providerSizeBytes > AudioPreprocessor.UNKNOWN_DURATION_MAX_FILE_BYTES
                ) CopyResult.FileTooLarge else null
            UriDurationProbe.SubtitleTrackPresent -> null
            UriDurationProbe.Unopenable -> null
        }
    }

    /**
     * TASK-1129: one bounded extractor open, no content reads beyond the
     * metadata (mirrors AudioPreprocessor's staged-file reads). The
     * per-container decision is [containerProbe]'s; this arm only gathers
     * the first audio track's mime and duration plus whether any track is
     * a text-subtitle track ([SubtitleExtractor.isTextSubtitleMime], so
     * the probe and the cue-import arm share one mime vocabulary). Any
     * open failure is [UriDurationProbe.Unopenable]: the gate fails toward
     * the copy, never refuses.
     */
    private fun probeUriDuration(context: Context, uri: Uri): UriDurationProbe {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            var audioMime: String? = null
            var audioDurationUs = 0L
            var hasTextSubtitleTrack = false
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (com.antivocale.app.transcription.SubtitleExtractor.isTextSubtitleMime(mime)) {
                    hasTextSubtitleTrack = true
                }
                if (audioMime == null && mime?.startsWith("audio/") == true) {
                    audioMime = mime
                    // A track with no KEY_DURATION is the metadata-less
                    // class, not a probe failure (getLong throws on a
                    // missing key).
                    audioDurationUs = runCatching { format.getLong(MediaFormat.KEY_DURATION) }
                        .getOrDefault(0L)
                }
            }
            containerProbe(audioMime, audioDurationUs, hasTextSubtitleTrack)
        } catch (e: Exception) {
            Log.w(TAG, "Duration probe could not open $uri", e)
            UriDurationProbe.Unopenable
        } finally {
            runCatching { extractor.release() }
        }
    }

    /** The provider's SIZE for the URI, or null when the provider reports
     *  none (the metadata-less byte bound then stays post-copy). */
    private fun queryProviderSizeBytes(context: Context, uri: Uri): Long? = try {
        context.contentResolver.query(
            uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst() && idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else null
        }
    } catch (e: Exception) {
        Log.w(TAG, "Could not query size for URI: $uri", e)
        null
    }

    /**
     * The ONE copy sequence (TASK-432 pre-copy gate over one provider
     * session, partial-file delete on failure, empty-file check; TASK-1129
     * duration gate first, before any provider IO): the random-name and
     * fixed-name arms share it so the sequence cannot drift between them.
     */
    private fun performCopy(
        context: Context,
        uri: Uri,
        outputFile: File,
        preCopyGate: PreCopyDurationGate?,
        durationProbe: (Uri) -> UriDurationProbe,
    ): CopyResult {
        // A streaming-capable request is never refused, so it must not even
        // pay the extractor open.
        if (preCopyGate?.backendCannotStream == true) {
            val probe = runCatching { durationProbe(uri) }
                .getOrDefault(UriDurationProbe.Unopenable)
            // One heap read feeds both ceilings (the volatile combined
            // bound and the stable heap-only classification bound).
            val maxHeapBytes = MemoryReadings.maxHeapBytes()
            val refusal = preCopyRefusal(
                preCopyGate,
                probe,
                // preCopyRefusal reads the size only for the
                // metadata-less class; the other variants ignore it.
                queryProviderSizeBytes(context, uri),
                AudioDurationPolicy.ceilingSeconds(
                    AudioDurationPolicy.DecodePath.WHOLE_FILE_PCM,
                    MemoryReadings.availableRamBytes(context),
                    maxHeapBytes),
                AudioDurationPolicy.heapOnlyCeilingSeconds(maxHeapBytes),
            )
            if (refusal != null) {
                Log.i(TAG, "Pre-copy duration gate refused $uri before staging: $refusal")
                return refusal
            }
        }
        var neededBytes = 0L
        return try {
            // Size and stream both come from the AssetFileDescriptor when
            // the provider offers one; unknown size fails open (the copy
            // itself will error visibly).
            val afd = try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")
            } catch (e: Exception) {
                Log.w(TAG, "Could not open AssetFileDescriptor for URI: $uri", e)
                null
            }
            if (afd != null) {
                afd.use {
                    neededBytes = it.length
                    if (neededBytes > 0 && !hasFreeSpace(context.filesDir.usableSpace, neededBytes)) {
                        Log.e(TAG, "Not enough free space for $uri: needs $neededBytes bytes")
                        return CopyResult.OutOfSpace(neededMb(neededBytes))
                    }
                    it.createInputStream()?.use { input ->
                        FileOutputStream(outputFile).use { output -> input.copyTo(output) }
                    } ?: throw java.io.FileNotFoundException("AssetFileDescriptor gave no stream")
                }
            } else {
                // Providers without AFD support: fall back to the plain stream.
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(outputFile).use { output ->
                        input.copyTo(output)
                    }
                } ?: run {
                    Log.e(TAG, "Could not open input stream for URI: $uri")
                    outputFile.delete()
                    return CopyResult.Unreadable
                }
            }
            if (outputFile.length() == 0L) {
                outputFile.delete()
                Log.e(TAG, "Shared content was empty for URI: $uri")
                return CopyResult.Unreadable
            }
            Log.i(TAG, "Copied ${outputFile.length()} bytes to ${outputFile.absolutePath}")
            CopyResult.Success(outputFile.absolutePath)
        } catch (e: Exception) {
            // Clean up any partially-written file so a flaky/revoked content provider
            // can't leak partial files into shared_audio/ until the 24h cleanup runs.
            val partialBytes = outputFile.length()
            outputFile.delete()
            // Fable adversarial review: a disk that fills MID-copy surfaces as
            // ENOSPC in the IOException; reporting that as Unreadable would be
            // a false reason. The bytes written so far are a lower bound on
            // what the copy needs.
            if (e is java.io.IOException && e.message?.contains("ENOSPC") == true) {
                Log.e(TAG, "Disk filled copying $uri after $partialBytes of ${if (neededBytes > 0) neededBytes else "unknown"} bytes", e)
                // Prefer the provider-declared size: the partial count alone
                // understates what a retry will need (free-that, fail-deeper).
                return CopyResult.OutOfSpace(neededMb(maxOf(neededBytes, partialBytes)))
            }
            Log.e(TAG, "Error copying file from URI: $uri", e)
            CopyResult.Unreadable
        }
    }

    /**
     * Resolves file extension from MIME type or URI.
     */
    private fun resolveExtension(uri: Uri, mimeType: String?): String? {
        // Try MIME type first
        extensionForMimeType(mimeType)?.let { return it }

        // Fall back to URI path. A ".bin" suffix is the same generic-binary
        // non-signal as the MIME answer above: the sniffer decides.
        val path = uri.path
        if (!path.isNullOrBlank()) {
            val lastDot = path.lastIndexOf('.')
            if (lastDot >= 0 && lastDot < path.length - 1) {
                val pathExt = path.substring(lastDot + 1).lowercase()
                if (pathExt != GENERIC_BINARY_EXTENSION) return pathExt
            }
        }

        return null
    }

    /**
     * TASK-785: extension resolution for caller-supplied descriptors (the
     * Open Transcribe provider receives a mime type and a file name, no
     * Uri). One vocabulary with the share path, same rules: parameters
     * stripped, generic "bin" treated as unresolved, file name consulted
     * only when the mime type says nothing.
     */
    fun resolveAudioExtension(mimeType: String?, fileName: String?): String? {
        extensionForMimeType(mimeType)?.let { return it }
        if (!fileName.isNullOrBlank()) {
            val lastDot = fileName.lastIndexOf('.')
            if (lastDot >= 0 && lastDot < fileName.length - 1) {
                val ext = fileName.substring(lastDot + 1).lowercase()
                if (ext != GENERIC_BINARY_EXTENSION) return ext
            }
        }
        return null
    }

    private fun extensionForMimeType(mimeType: String?): String? {
        if (mimeType.isNullOrBlank()) return null
        // Strip parameters like "; codecs=opus" from MIME type
        // e.g., "audio/ogg; codecs=opus" -> "audio/ogg"
        val baseMimeType = mimeType.split(";").first().trim()

        // Try MimeTypeMap first. "bin" is its generic-binary answer for
        // application/octet-stream on modern Android, not a real format
        // signal; accepting it made the TASK-519 sniffer unreachable
        // (ACR Phone shares were named ".bin" without the magic bytes
        // ever being read). Treat it as unresolved so the URI path and
        // the sniffer get their turn.
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(baseMimeType)
        if (!ext.isNullOrBlank() && ext.lowercase() != GENERIC_BINARY_EXTENSION) {
            return ext.lowercase()
        }

        // Fallback: manual mapping for common audio and video container types.
        // Covers MIME types that MimeTypeMap does not resolve and the
        // application/* misclassification some senders apply to video shares.
        val manualExt = when (baseMimeType.lowercase()) {
            // Audio
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/mp4", "audio/m4a" -> "m4a"
            "audio/ogg", "application/ogg" -> "ogg"
            "audio/wav", "audio/x-wav" -> "wav"
            "audio/aac" -> "aac"
            "audio/flac" -> "flac"
            "audio/3gpp" -> "3gp"
            "audio/amr" -> "amr"
            "audio/opus" -> "opus"
            // Video (audio container only). Keep in sync with VIDEO_EXTENSIONS above.
            "video/mp4" -> "mp4"
            "video/m4v" -> "m4v"
            "video/x-matroska", "application/x-matroska" -> "mkv"
            "video/webm" -> "webm"
            "video/quicktime" -> "mov"
            "video/3gpp2" -> "3g2"
            // Some senders tag .mp4 shares as application/mp4; without this the
            // file resolves to null and is rejected despite valid bytes.
            "application/mp4" -> "mp4"
            // TASK-677 (GH #92 import half): subtitle MIMEs keep their
            // extension so the share flow can route the file to the
            // subtitle import instead of the audio path.
            in com.antivocale.app.transcription.SubtitleExtractor.SHARE_SUBTITLE_MIME_TO_EXTENSION ->
                com.antivocale.app.transcription.SubtitleExtractor
                    .SHARE_SUBTITLE_MIME_TO_EXTENSION.getValue(baseMimeType.lowercase())
            else -> null
        }
        return manualExt?.lowercase()
    }

    /**
     * TASK-519 (GH #95): magic-byte sniffing for content URIs whose extension
     * and MIME type both fail to resolve (ACR Phone and other call recorders
     * share via content:// URIs with no extension and application/octet-stream).
     * Reads the first bytes of the stream and matches known audio/video
     * container signatures; returns the extension or null.
     */
    private fun sniffExtension(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val header = ByteArray(16)
                var offset = 0
                // InputStream.read may return fewer bytes than asked; fill
                // the header buffer to the stream's end so the signatures
                // that live deeper in the header (WAV's WAVE at offset 8,
                // ftyp's brand at 8) are not truncated into a null result.
                while (offset < header.size) {
                    val read = input.read(header, offset, header.size - offset)
                    if (read < 0) break
                    offset += read
                }
                if (offset == 0) return null
                AudioFormatSniffer.detect(header.sliceArray(0 until offset))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not sniff format from URI: $uri", e)
            null
        }
    }

    /**
     * Cleans up old shared audio files to save storage.
     * Call periodically (e.g., on app start).
     *
     * @param context Application context
     * @param maxAgeMs Maximum age in milliseconds (default: 24 hours)
     */
    /**
     * TASK-934: best-effort reclaim of one already-staged copy. Every
     * non-enqueue arm (duplicate Open, chooser cancel/gone, advisory
     * decline) calls this on an IO coroutine; a failure parks the file for
     * the [cleanupOldFiles] sweep instead of throwing into the arm.
     * Returns whether the file is gone after the attempt (TASK-1187: the
     * skip trace logs it); the pre-existing callers ignore it.
     */
    fun deleteStagedCopy(path: String): Boolean =
        runCatching { File(path).delete() }.getOrDefault(false)

    /** TASK-1335: the staging dir itself, the deferred orphan sweep's scan
     *  root. One owner of the directory name for this file: every same-file
     *  construction goes through here. Two OUT-OF-FILE sites still spell
     *  the path inline and stay out of this change on purpose
     *  (VoiceNoteTreeGrant's tree-copy staging, TaskerRequestReceiver's
     *  allowlist read); they are the declared drift surface this gate
     *  names, matching the prefix note below. */
    fun stagedCopyDir(context: Context): File =
        File(context.filesDir, SHARED_AUDIO_DIR)

    /**
     * TASK-1335: the fixed name prefix both voice-note producers stage
     * under (VoiceNoteTreeGrant, VoiceNoteAutoTranscriber spell it inline
     * at their own construction sites, a pre-diff habit; this named owner
     * exists so the sweep's (a) gate cannot drift from a silent literal
     * edit here).
     */
    internal const val VOICENOTE_STAGED_PREFIX = "voicenote_"

    /**
     * TASK-1335: did THIS app stage the file? The deferred orphan sweep
     * only ever reclaims copies the app itself created: the share/browse
     * staging shape ([isStagedCopyName], the one owner of that contract)
     * and the voice-note producers' fixed [VOICENOTE_STAGED_PREFIX].
     * Anything else under the directory arrived some other way
     * (docs/testing-spi.md tells operators to copy a clip in by hand) and
     * is never ours to take.
     */
    fun isAppStagedName(name: String): Boolean =
        isStagedCopyName(name) || name.startsWith(VOICENOTE_STAGED_PREFIX)

    /**
     * Cleans up old shared audio files to save storage.
     * Call periodically (e.g., on app start).
     *
     * @param context Application context
     * @param maxAgeMs Maximum age in milliseconds (default: 24 hours)
     * @param exemptPaths Absolute paths a sweep must never delete:
     *   TASK-1037 passes every live transcription session's source file, or
     *   a parked session's audio would be deleted out from under its Resume
     *   action (the dead-Retry lesson of TASK-684, this time preventive).
     */
    fun cleanupOldFiles(
        context: Context,
        maxAgeMs: Long = 24 * 60 * 60 * 1000L,
        exemptPaths: Set<String> = emptySet(),
    ) {
        try {
            val outputDir = stagedCopyDir(context)
            if (!outputDir.exists()) return

            val now = System.currentTimeMillis()
            var cleaned = 0

            outputDir.listFiles()?.forEach { file ->
                if (file.absolutePath in exemptPaths) {
                    Log.d(TAG, "Cleanup skipped (live session source): ${file.name}")
                    return@forEach
                }
                if (now - file.lastModified() > maxAgeMs) {
                    if (file.delete()) {
                        cleaned++
                    }
                }
            }

            if (cleaned > 0) {
                Log.i(TAG, "Cleaned up $cleaned old shared audio files")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error cleaning up old files", e)
        }
    }

    /**
     * TASK-1114 (GH #194): where a History row's stored audio path points,
     * for the original-audio share option. Text-only rows and blank or
     * foreign-scheme paths are [AudioShareSource.Unreachable]; the option
     * simply does not render for them.
     */
    sealed interface AudioShareSource {
        object Unreachable : AudioShareSource
        data class LocalFile(val file: File) : AudioShareSource
        data class ContentUri(val uri: Uri) : AudioShareSource
    }

    /** TASK-1195: internal so ExportFileNamer.realSourceName can reject
     *  this fallback as a non-name instead of mirroring the literal. */
    internal const val AUDIO_SHARE_FALLBACK_NAME = "recording"
    private const val AUDIO_SHARE_FALLBACK_MIME = "application/octet-stream"

    /** Maps a stored log path to its share source. Pure: no Context touched. */
    fun audioShareSource(path: String?): AudioShareSource = when {
        path.isNullOrBlank() -> AudioShareSource.Unreachable
        path.startsWith("/") -> AudioShareSource.LocalFile(File(path))
        path.startsWith("content", ignoreCase = true) ->
            AudioShareSource.ContentUri(Uri.parse(path))
        else -> AudioShareSource.Unreachable
    }

    /**
     * True when the row's audio bytes can be opened right now. Owns its IO
     * discipline, so callers may invoke it from any dispatcher. A null
     * openInputStream is unreadable, not a success.
     */
    suspend fun isAudioReadable(context: Context, path: String?): Boolean =
        withContext(Dispatchers.IO) {
            when (val source = audioShareSource(path)) {
                is AudioShareSource.LocalFile -> source.file.isFile && source.file.canRead()
                is AudioShareSource.ContentUri -> runCatching {
                    val stream = context.contentResolver.openInputStream(source.uri)
                    stream?.close()
                    stream != null
                }.getOrDefault(false)
                AudioShareSource.Unreachable -> false
            }
        }

    /**
     * The staged copy's name: the source's display name, falling back to the
     * URI's last segment, then a neutral word. Pure; the provider display
     * name is resolved eagerly by the caller ([queryAudioDisplayName]) so
     * the JVM tests need no provider. Every name is normalized the
     * ExportFileNamer way (separators stripped, "." and ".." rejected),
     * so a provider-supplied name never stages outside cacheDir/share.
     */
    internal fun audioShareDisplayName(
        source: AudioShareSource,
        providerDisplayName: String? = null,
    ): String {
        val raw = when (source) {
            is AudioShareSource.LocalFile -> source.file.name
            is AudioShareSource.ContentUri ->
                providerDisplayName ?: source.uri.lastPathSegment ?: AUDIO_SHARE_FALLBACK_NAME
            AudioShareSource.Unreachable -> AUDIO_SHARE_FALLBACK_NAME
        }
        return ExportFileNamer.sanitizeBaseName(raw) ?: AUDIO_SHARE_FALLBACK_NAME
    }

    /** Known audio extensions whose honest type MimeTypeMap routinely
     *  misses; the constants stand in before octet-stream so an opus share
     *  does not announce itself as a generic binary blob. */
    private val KNOWN_AUDIO_MIME = mapOf(
        "opus" to "audio/opus",
        "ogg" to "audio/ogg",
        "oga" to "audio/ogg",
        "m4a" to "audio/mp4",
        "mp3" to "audio/mpeg",
        "wav" to "audio/x-wav",
        "aac" to "audio/aac",
        "amr" to "audio/amr",
        "flac" to "audio/flac",
    )

    /**
     * The share intent's MIME type from the shared name's extension; the
     * mapper is injected so the tests pin the fallback without MimeTypeMap.
     */
    internal fun audioShareMime(
        displayName: String,
        mimeFromExtension: (String) -> String? = {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(it)
        },
    ): String {
        val ext = displayName.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return AUDIO_SHARE_FALLBACK_MIME
        return mimeFromExtension(ext) ?: KNOWN_AUDIO_MIME[ext] ?: AUDIO_SHARE_FALLBACK_MIME
    }

    /**
     * TASK-1114 (GH #194): share the row's ORIGINAL audio file from the
     * History format picker. The app's own local file is handed to the
     * FileProvider in place (no copy); a content source stages into
     * cacheDir/share under its display name (a re-share replaces the staged
     * copy; the cache is OS-reclaimed, same as the text-file arms). Guarded
     * end to end: a share tap must never crash.
     */
    fun shareOriginalAudio(
        scope: CoroutineScope,
        context: Context,
        path: String?,
    ) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                when (val source = audioShareSource(path)) {
                    AudioShareSource.Unreachable ->
                        Log.w(TAG, "Original audio share without a reachable source: $path")
                    is AudioShareSource.LocalFile ->
                        dispatchAudioShare(context, source.file)
                    is AudioShareSource.ContentUri -> shareContentUri(context, source)
                }
            }.onFailure { Log.w(TAG, "Original audio share failed", it) }
        }
    }

    /**
     * The content arm: resolve the display name, gate the cache against the
     * provider's reported size when it is cheaply available, stage one
     * complete copy (a failed copy leaves no partial file behind), and
     * dispatch preferring the provider's own MIME type.
     */
    private suspend fun shareContentUri(context: Context, source: AudioShareSource.ContentUri) {
        val displayName = audioShareDisplayName(
            source, queryAudioDisplayName(context, source.uri))
        val staged = stageAudioShareCopy(context, displayName)
        // Size and stream both come from the AssetFileDescriptor when the
        // provider offers one; unknown size fails open (the hardened copy
        // below errors visibly instead).
        val afd = try {
            context.contentResolver.openAssetFileDescriptor(source.uri, "r")
        } catch (e: Exception) {
            Log.w(TAG, "Could not open AssetFileDescriptor for URI: ${source.uri}", e)
            null
        }
        try {
            if (afd != null && afd.length > 0 &&
                !hasFreeSpace(context.cacheDir.usableSpace, afd.length)
            ) {
                Log.w(TAG, "Not enough cache space to stage ${source.uri}: needs ${afd.length} bytes")
                return
            }
            val input = afd?.createInputStream()
                ?: context.contentResolver.openInputStream(source.uri)
                ?: throw java.io.FileNotFoundException("No stream for ${source.uri}")
            try {
                FileOutputStream(staged).use { input.copyTo(it) }
            } catch (e: Exception) {
                // A failed copy leaves no partial file for a later share to
                // hand out as if it were the whole recording.
                staged.delete()
                throw e
            }
            val providerMime = try {
                context.contentResolver.getType(source.uri)
            } catch (e: Exception) {
                Log.w(TAG, "Could not resolve MIME for URI: ${source.uri}", e)
                null
            }
            dispatchAudioShare(context, staged, providerMime)
        } finally {
            afd?.close()
        }
    }

    private fun stageAudioShareCopy(context: Context, displayName: String): File {
        val shareDir = File(context.cacheDir, "share").apply { mkdirs() }
        return File(shareDir, displayName)
    }

    /** Failure feedback stays Log.w-only, matching the existing text share arms. */
    private suspend fun dispatchAudioShare(context: Context, file: File, mime: String? = null) {
        val sendIntent = Intent().apply {
            action = Intent.ACTION_SEND
            type = mime ?: audioShareMime(file.name)
            putExtra(
                Intent.EXTRA_STREAM,
                FileProvider.getUriForFile(
                    context, context.packageName + ".fileprovider", file))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // The share rides the application scope with the APPLICATION
            // context (it must outlive the row): startActivity outside an
            // Activity context requires the new-task flag or it throws
            // (the silent no-chooser failure the device trial caught).
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        withContext(Dispatchers.Main) {
            // The flag rides the CHOOSER: createChooser builds a fresh
            // intent and does not carry NEW_TASK over from the inner one,
            // so flagging only sendIntent still throws from the
            // application context (the 21:55 device capture).
            context.startActivity(
                Intent.createChooser(sendIntent, context.getString(R.string.share_audio))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun queryAudioDisplayName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && idx >= 0) cursor.getString(idx) else null
        }
    } catch (e: Exception) {
        Log.w(TAG, "Could not query display name for URI: $uri", e)
        null
    }
}
