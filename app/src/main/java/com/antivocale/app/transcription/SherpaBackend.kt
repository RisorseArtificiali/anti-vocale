package com.antivocale.app.transcription

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.catalog.CatalogEntry
import com.antivocale.app.data.catalog.CatalogVariant
import com.antivocale.app.data.download.CatalogModelValidator
import com.antivocale.app.data.download.PinHeals
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineStream
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.util.CrashReporter
import com.antivocale.app.util.NativeKeepAlive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File

/**
 * ONE catalog-driven transcription backend for every built-in sherpa-onnx model.
 *
 * Everything that used to be per-model backend code is now catalog data:
 *  - the model family (offline vs online recognizer) from the entry `runtime`,
 *  - the native config shape from the entry `modelType`
 *    (`nemo_transducer` → OfflineTransducer, `whisper` → OfflineWhisper,
 *    `qwen3_asr` → OfflineQwen3Asr, `""` + online → OnlineTransducer),
 *  - the file roles (encoder/decoder/joiner/tokens/conv_frontend/tokenizer) from
 *    the entry's variant file names,
 *  - the tuning knobs (tail silence padding, Whisper tailPaddings, Qwen3
 *    blankPenalty/maxNewTokens, chunk duration) from the entry `flags`.
 *
 * The five built-ins are five instances of this class, one per catalog entry
 * (see [BuiltInBackendIds] and the DI module).
 */
class SherpaBackend(
    val entryId: String,
    /** TASK-994: the personal dictionary feeds the per-family biasing
     *  surfaces (Qwen3's stream hotwords first; request-time reads, the
     *  whistle TASK-858 pattern). */
    private val preferences: PreferencesManager,
) : TranscriptionBackend {

    companion object {
        /**
         * TASK-994: the hotwords head's share of qwen3's maxTotalLen=1024
         * token budget. ~80 chars is roughly 20 tokens: enough for a handful
         * of names, small enough that the audio side never pays for the
         * dictionary (the impl silently shrinks audio on overflow).
         */
        const val QWEN3_HOTWORDS_MAX_CHARS = 80

        /**
         * TASK-1033: the ONE offline feed, tail pad concatenated. sherpa's
         * OfflineStream finalizes the feature extractor inside every
         * acceptWaveform (offline-stream.cc calls fbank_->InputFinished()
         * per feed), so a SECOND acceptWaveform on the same stream aborts
         * the process natively ("AcceptWaveform called after
         * InputFinished() was called."; deterministic on the RMX3853 with
         * the parakeet tail pad, sherpa 2.0.2, pre-existing in v1.17.0).
         * The pad keeps its WER effect as trailing samples of the single
         * feed, the same merged shape ExternalSherpaBackend's offline arm
         * already uses.
         */
        internal fun offlineFeed(
            samples: FloatArray,
            sampleRate: Int,
            tailPadSeconds: Double,
            tail: TailSilenceBuffer,
        ): FloatArray =
            if (tailPadSeconds > 0) {
                samples + tail.get((sampleRate * tailPadSeconds).toInt())
            } else samples


        /**
         * TASK-994 phase 3: the streaming Nemotron vocab file name (its
         * tokenizer differs from the offline NeMo exports; extracted from
         * the streaming .nemo on the nvidia repo, sha 0139960759...).
         */
        const val STREAMING_VOCAB_FILE = com.antivocale.app.data.BIASING_VOCAB_FILE
        /**
         * TASK-874: the streaming decode method. The desktop A/B (TASK-530,
         * 2026-10-24, 11-clip Italian set) showed modified_beam_search beats
         * greedy on this model family: WER 9.3% vs 10.3% at +13-20% wall, the
         * OPPOSITE of the Parakeet greedy-vs-beam precedent (identical quality,
         * 3x cost) that justified greedy elsewhere. Gated on the device A/B leg
         * before this ships: the phone must show the same ratio, not the
         * Parakeet-like collapse. Used by the BUILT-IN streaming entry
         * unconditionally and by ExternalSherpaBackend's streaming imports
         * when biasing is armed (unarmed imports stay greedy: beam on
         * unmeasured user exports is a per-family measurement, while armed
         * must switch because the native greedy branch never constructs
         * the bpe encoder, TASK-1011).
         */
        internal const val STREAMING_DECODING_METHOD = "modified_beam_search"

        /** TASK-874: beam width matching the A/B arm that won. */
        internal const val STREAMING_MAX_ACTIVE_PATHS = 4

        private const val TAG = "SherpaBackend"

        // Required model files for a nemo_transducer (Parakeet TDT) model.
        val REQUIRED_MODEL_FILES = listOf(
            "encoder.int8.onnx",
            "decoder.int8.onnx",
            "joiner.int8.onnx",
            "tokens.txt"
        )

        // Canonical role names, resolved BY PREFIX, not by list position: reordering
        // REQUIRED_MODEL_FILES must never silently repoint a role. The external-model
        // importer copies/renames sources onto these names and the external engine
        // loads them, so both resolve the roles here rather than in parallel copies.
        val CANONICAL_ENCODER = REQUIRED_MODEL_FILES.first { it.startsWith("encoder") }
        val CANONICAL_DECODER = REQUIRED_MODEL_FILES.first { it.startsWith("decoder") }
        val CANONICAL_JOINER = REQUIRED_MODEL_FILES.first { it.startsWith("joiner") }
        val CANONICAL_TOKENS = REQUIRED_MODEL_FILES.first { it.startsWith("tokens") }

        /** Single-model families (SenseVoice, Dolphin): the one model file's
         *  canonical name, the owner both families alias so a rename on one
         *  side cannot re-point the other. Deliberately NOT derived:
         *  REQUIRED_MODEL_FILES is the transducer set, and single-model
         *  families have no list here to derive from (review round). */
        const val CANONICAL_MODEL = "model.int8.onnx"

        /**
         * Metadata keys a transducer encoder must carry for [modelType], shared by the
         * external-model importer (import-time validation) and the external engine
         * (load-time validation) so the two cannot drift: the nemo loader's
         * vocab_size + subsampling_factor + model_type for nemo_transducer ONLY;
         * every other modelType demands nothing (qwen3's vocab lives in the
         * tokenizer dir; plain zipformers and qwen3 exports carry no encoder
         * metadata their loaders would read, TASK-667 device-found).
         */
        fun requiredTransducerMetadataKeys(modelType: String): List<String> = when (modelType) {
            "nemo_transducer" -> listOf("vocab_size", "subsampling_factor", "model_type")
            // GH #68 + TASK-667: every other loader (qwen3's vocab lives in the
            // tokenizer dir; plain zipformers of every k2-fsa release carry no
            // encoder metadata the plain-transducer loader would read;
            // desktop-decoded clean on the pinned sherpa version) demands nothing.
            // Demanding vocab_size for "" rejected the catalog's OWN
            // zipformer entries at import time. The wrong-family guard for
            // "" is the file-shape plan (encoder/decoder/joiner roles), not
            // metadata; the streaming-vs-offline flag mismatch is caught by
            // [TransducerSupport.streamingFlagMismatch] at import and load
            // (TASK-720), routed by export shape: [zipformerGraphIsStreaming]
            // for k2 zipformer exports, chunk_shift presence for NeMo
            // EncDec exports.
            else -> emptyList()
        }

        /**
         * Metadata keys a built-in catalog entry's encoder must carry: the entry's
         * flags.metaKeys when declared (per-model override — Parakeet/GigaAM (nemo) need
         * all three, Nemotron online carries only vocab_size), else the modelType default.
         * Catalog-driven so a tuned key list lives in the catalog, not in each backend.
         */
        fun requiredMetadataKeys(entry: CatalogEntry): List<String> =
            // TASK-412: null = not declared (modelType default); an explicit
            // empty list = require nothing (the catalog channel, replacing the
            // qwen3 code branch's reason to exist).
            entry.flags.metaKeys ?: requiredTransducerMetadataKeys(entry.modelType)

        // TASK-413: internal (not private) so MetadataFixturesContractTest can
        // assert the fixtures' recorded scan window against the production
        // window; the extractor and the scanner must read the same regions.
        @VisibleForTesting
        internal const val ONNX_METADATA_SCAN_LIMIT: Long = 2L * 1024 * 1024

        /**
         * ONNX metadata key carrying an export's declared mel-band count.
         * The importer probes it against the family table at registration
         * (TASK-1119: a mismatch dies named at import instead of surfacing
         * later as a native load failure or a garbage decode, the GH #68
         * class); exports without the key fail open.
         */
        const val FEAT_DIM_METADATA_KEY = "feat_dim"

        /** The encoder metadata key carrying the export's author shape
         *  ("EncDec*" for NeMo exports, "zipformer2"/... for icefall k2);
         *  the discriminator both the streaming-flag gate and the import
         *  value gate key on (TASK-1149). */
        const val MODEL_TYPE_METADATA_KEY = "model_type"

        /**
         * ONNX metadata key marking the GigaAM encoder class, meaningful ONLY
         * on the nemo_transducer path (no other sherpa loader reads it).
         * Sherpa parses it as a non-negative int (the metadata macro EXITS
         * the process on a negative value), and the transducer nemo_impl's
         * PostInit then FORCES the 64-bin GigaAM front-end, overriding both
         * the FeatureConfig we pass and the encoder's own feat_dim. The
         * importer therefore treats a declared positive feat_dim as
         * authoritative for the whole nemo subtype and rejects a bad
         * is_giga_am value at import time (TASK-1146): the family mel bands
         * are inert there.
         */
        const val IS_GIGA_AM_METADATA_KEY = "is_giga_am"

        /**
         * Returns the metadata keys from [requiredKeys] that are NOT present in [file].
         *
         * ONNX stores metadata_props (protobuf key-value pairs); writers place them
         * near either END of the file (see [readHeadAndTail]), so we scan the head
         * and tail regions once and test every key against both buffers.
         * Missing file returns every key as missing.
         *
         * This prevents native crashes: sherpa-onnx calls exit(255) when required metadata
         * (e.g. vocab_size) is missing, killing the process with no catchable exception (1.13.x behavior; 2.0.0 converts these to catchable Java exceptions, #3988).
         */
        fun missingOnnxMetadata(
            file: File,
            requiredKeys: List<String>,
            maxScanBytes: Long = ONNX_METADATA_SCAN_LIMIT
        ): List<String> {
            if (requiredKeys.isEmpty()) return emptyList()
            // Treat unreadable as "all metadata missing" so the caller shows a clear
            // ModelLoadError instead of letting an IOException propagate uncaught.
            val regions = readHeadAndTail(file, maxScanBytes)
            if (regions.isEmpty()) return requiredKeys
            // A key written in EITHER region satisfies the requirement.
            return missingOnnxMetadataKeys(regions, requiredKeys)
        }

        /**
         * Key-presence check plus one value lookup over the head+tail scan regions
         * (each read once): returns the missing required keys together with the
         * value of [valueKey] (null when
         * [valueKey] is null, or when the key/file is absent or unreadable). Serves
         * callers that run both [missingOnnxMetadata] and [onnxMetadataValue] on the
         * same file (importer registration, external engine init) without reading the
         * 2MB tail twice.
         */
        fun missingOnnxMetadataAndValue(
            file: File,
            requiredKeys: List<String>,
            valueKey: String?,
            maxScanBytes: Long = ONNX_METADATA_SCAN_LIMIT
        ): Pair<List<String>, String?> {
            // No keys and no value to read: skip the tail scan entirely
            // (review round: the empty-gate families paid a 2 MiB read on
            // every initialize and every post-idle re-initialization for
            // bytes nothing consumed; the sibling missingOnnxMetadata
            // already short-circuits this way).
            if (requiredKeys.isEmpty()) return emptyList<String>() to null
            // (an empty key list also voids the value read: the plausible-
            // value check exists to sanity-check a REQUIRED key, and the
            // metadata-free families paid a 2 MiB scan per init for a
            // value nothing consumed; review round, TASK-667.)
            val regions = readHeadAndTail(file, maxScanBytes)
            if (regions.isEmpty()) return requiredKeys to null
            val value = valueKey?.let { key ->
                regions.firstNotNullOfOrNull { region -> onnxMetadataValueBytes(region, key) }
            }
            val missing = missingOnnxMetadataKeys(regions, requiredKeys)
            return missing to value
        }

        /**
         * Reads the head and tail scan regions of [file] (each up to [maxScanBytes]).
         * ONNX metadata_props sit outside the graph blob, but WHERE depends on the
         * writer: python-onnx serializes the graph (field 7) before metadata_props
         * (field 14), putting them near the END, while other exporters (the
         * bnoordhuis canary-1b-v2 encoders) emit them at the very START. Scanning
         * both ends covers every layout we have seen without reading gigabytes of
         * tensor data. Empty list when the file is missing/empty/unreadable (the
         * sentinel each caller picks for its own error handling).
         */
        private fun readHeadAndTail(file: File, maxScanBytes: Long): List<ByteArray> {
            if (!file.exists() || file.length() == 0L) return emptyList()
            val fileSize = file.length()
            if (fileSize <= 2 * maxScanBytes) {
                // The regions overlap or touch: one full read covers both.
                val data = ByteArray(fileSize.toInt())
                return try {
                    java.io.RandomAccessFile(file, "r").use { raf -> raf.readFully(data) }
                    listOf(data)
                } catch (e: java.io.IOException) {
                    emptyList()
                }
            }
            val head = ByteArray(maxScanBytes.toInt())
            val tail = ByteArray(maxScanBytes.toInt())
            val tailStart = fileSize - maxScanBytes
            return try {
                java.io.RandomAccessFile(file, "r").use { raf ->
                    raf.readFully(head)
                    raf.seek(tailStart)
                    raf.readFully(tail)
                }
                // Tail first: python-onnx serializes metadata_props after the
                // graph (the tail), so the common layout's genuine entry wins
                // over any stray key-shaped bytes in the head's tensor data.
                listOf(tail, head)
            } catch (e: java.io.IOException) {
                emptyList()
            }
        }

        /**
         * Returns the metadata keys from [requiredKeys] whose UTF-8 bytes do not appear as a
         * contiguous subsequence in [data]. Pure (no I/O) so it can be unit-tested directly.
         */
        @JvmStatic
        @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
        internal fun missingOnnxMetadataKeys(data: ByteArray, requiredKeys: List<String>): List<String> =
            missingOnnxMetadataKeys(listOf(data), requiredKeys)

        /**
         * Regions form: a key is present when its UTF-8 bytes appear in ANY
         * scanned region (head or tail). An empty key is vacuously present
         * (never reported missing), matching the single-buffer form.
         */
        @JvmStatic
        @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
        internal fun missingOnnxMetadataKeys(regions: List<ByteArray>, requiredKeys: List<String>): List<String> {
            return requiredKeys.filter { key ->
                val needle = key.toByteArray(Charsets.UTF_8)
                needle.isNotEmpty() && regions.none { region -> containsSubsequence(region, needle) }
            }
        }

        /**
         * Returns the VALUE of metadata prop [key] in [file], or null when absent/unreadable.
         *
         * ONNX metadata_props are protobuf StringStringEntryProto pairs (field 1 = key,
         * field 2 = value, both length-prefixed). The scan reads the head and tail regions once each (same
         * window as [missingOnnxMetadata]), locates the key bytes, and parses the following
         * length-delimited value (tag 0x12 + varint length). Key occurrences not followed by
         * a value tag are skipped, so stray key text cannot fool the parser.
         */
        fun onnxMetadataValue(
            file: File,
            key: String,
            maxScanBytes: Long = ONNX_METADATA_SCAN_LIMIT
        ): String? {
            val regions = readHeadAndTail(file, maxScanBytes)
            return regions.firstNotNullOfOrNull { region -> onnxMetadataValueBytes(region, key) }
        }

        /**
         * TASK-720: streaming-vs-offline discriminator for plain zipformers,
         * verified on real exports both ways (eval host, 2026-09-29):
         * streaming encoders carry `decode_chunk_len` (and friends like
         * encoder_dims/T/num_encoder_layers) plus comment "streaming
         * zipformer2"; offline ones carry neither key and comment
         * "non-streaming zipformer2" (whose startsWith("streaming") is
         * false, the trap a naive contains() would fall into). Null when
         * neither marker is readable: undeterminable, callers fail open.
         */
        fun zipformerGraphIsStreaming(encoderFile: File, maxScanBytes: Long = ONNX_METADATA_SCAN_LIMIT): Boolean? {
            val regions = readHeadAndTail(encoderFile, maxScanBytes)
            return regions.firstNotNullOfOrNull { region -> zipformerGraphIsStreamingBytes(region) }
        }

        /** Pure half of [zipformerGraphIsStreaming], unit-testable on raw bytes. */
        @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
        internal fun zipformerGraphIsStreamingBytes(data: ByteArray): Boolean? {
            if (onnxMetadataValueBytes(data, "decode_chunk_len") != null) return true
            val comment = onnxMetadataValueBytes(data, "comment")?.trim() ?: return null
            return comment.lowercase().startsWith("streaming")
        }

        /** Pure (no I/O) value parser behind [onnxMetadataValue], unit-testable directly. */
        @JvmStatic
        @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
        internal fun onnxMetadataValueBytes(data: ByteArray, key: String): String? {
            val needle = key.toByteArray(Charsets.UTF_8)
            if (needle.isEmpty()) return null
            var i = indexOfSubsequence(data, needle)
            while (i >= 0) {
                val p = parseLengthPrefixedValue(data, i + needle.size)
                if (p != null) return p
                i = indexOfSubsequence(data, needle, fromIndex = i + 1)
            }
            return null
        }

        /**
         * Parses a protobuf length-delimited field value at [start]: tag 0x12 (field 2,
         * wire type 2), varint length, then that many UTF-8 bytes. Null when [start] does
         * not hold that shape (the key occurrence is not a metadata entry).
         */
        private fun parseLengthPrefixedValue(data: ByteArray, start: Int): String? {
            if (start >= data.size || data[start] != 0x12.toByte()) return null
            var p = start + 1
            var len = 0L
            var shift = 0
            while (p < data.size) {
                val b = data[p++].toInt() and 0xFF
                len = len or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) break
                shift += 7
                if (shift > 35) return null
            }
            if (len < 1 || len > data.size - p) return null
            return String(data, p, len.toInt(), Charsets.UTF_8)
        }

        /**
         * Index of the first occurrence of [needle] as a contiguous byte subsequence of
         * [haystack][0..[length]) at or after [fromIndex], -1 when absent. The single
         * byte-scanner definition: the metadata checks here and the importer's
         * split-ONNX sidecar scan both express their loops through it. [length] allows
         * scanning a prefix of a larger reused buffer.
         */
        @JvmStatic
        @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
        internal fun indexOfSubsequence(
            haystack: ByteArray,
            needle: ByteArray,
            fromIndex: Int = 0,
            length: Int = haystack.size,
        ): Int {
            val lastStart = length - needle.size
            var i = maxOf(fromIndex, 0)
            while (i <= lastStart) {
                var j = 0
                while (j < needle.size && haystack[i + j] == needle[j]) j++
                if (j == needle.size) return i
                i++
            }
            return -1
        }

        /** Returns true if [haystack] contains [needle] as a contiguous byte subsequence. */
        @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
        internal fun containsSubsequence(haystack: ByteArray, needle: ByteArray): Boolean =
            indexOfSubsequence(haystack, needle) >= 0

        /**
         * The file roles of a catalog [variant] resolved FROM THE CATALOG FILE NAMES
         * (contains-matching, so GigaAM's `gigaam_v3_e2e_rnnt_encoder_int8.onnx` and
         * Whisper's `turbo-encoder.int8.onnx` both resolve). No role is ever implied by
         * list position.
         */
        @VisibleForTesting
        internal fun resolveRoles(variant: CatalogVariant): Roles {
            val files = variant.files.map { it.name }
            fun firstMatching(vararg markers: String): String? =
                files.firstOrNull { f -> markers.any { f.contains(it) } }
            val tokenizerDir = files.firstOrNull { it.contains("/") }?.substringBefore("/")
            return Roles(
                encoder = firstMatching("encoder") ?: error(
                    "entry variant '${variant.name}' has no encoder file (files=$files)"),
                decoder = firstMatching("decoder") ?: error(
                    "entry variant '${variant.name}' has no decoder file (files=$files)"),
                joiner = firstMatching("joiner", "joint"),
                tokens = firstMatching("tokens"),
                convFrontend = firstMatching("conv_frontend"),
                tokenizerDir = tokenizerDir,
            )
        }

        /** The roles every modelType requires to be present in [Roles]. */
        @VisibleForTesting
        internal fun requiredRoleNames(modelType: String): List<String> = when (modelType) {
            "nemo_transducer" -> listOf("encoder", "decoder", "joiner", "tokens")
            "whisper" -> listOf("encoder", "decoder", "tokens")
            "qwen3_asr" -> listOf("convFrontend", "encoder", "decoder", "tokenizerDir")
            "" -> listOf("encoder", "decoder", "joiner", "tokens")
            else -> throw IllegalArgumentException("unsupported catalog modelType '$modelType'")
        }
    }

    /** The file roles a catalog variant declares; built from the variant's file names. */
    data class Roles(
        val encoder: String,
        val decoder: String,
        val joiner: String? = null,
        val tokens: String? = null,
        val convFrontend: String? = null,
        val tokenizerDir: String? = null,
    ) {
        fun requireRole(name: String): String = when (name) {
            "encoder" -> encoder
            "decoder" -> decoder
            "joiner" -> joiner ?: error("role '$name' not present")
            "tokens" -> tokens ?: error("role '$name' not present")
            "convFrontend" -> convFrontend ?: error("role '$name' not present")
            "tokenizerDir" -> tokenizerDir ?: error("role '$name' not present")
            else -> error("unknown role '$name'")
        }
    }

    private val entry: CatalogEntry
        get() = requireNotNull(BundledCatalog.byId(entryId)) { "catalog missing entry '$entryId'" }

    override val id: String = entryId
    override val displayName: String = entryId
    override val supportsAudio: Boolean = true
    override val supportsText: Boolean = false

    /** Catalog `flags.chunkDurationSeconds` (>0 chunks long audio, 0 = whole clip in one pass). */
    override val maxChunkDurationSeconds: Int?
        get() = BundledCatalog.byId(entryId)?.flags?.chunkDurationSeconds?.takeIf { it > 0 }

    /**
     * TASK-816: only the whisper built-in loops (TASK-792 scoreboard); the
     * qwen3 guard is native inside sherpa, the other modelTypes stay on the
     * capability default.
     */
    override val trimsDegenerateRepetition: Boolean
        get() = entry.modelType == "whisper"

    // @Volatile: the idle-unload timer frees these on Dispatchers.Default while
    // transcriptions start on Dispatchers.IO; a stale non-null read after an
    // unload would be a use-after-free on the native handle.
    @Volatile private var offlineRecognizer: OfflineRecognizer? = null
    @Volatile private var onlineRecognizer: OnlineRecognizer? = null
    private var modelDir: String? = null
    /** TASK-994 review: the construction-time streaming-biasing arming. The
     *  per-request hotwords gate reads THIS, never a fresh file stat: the
     *  supplement pass can land the vocab mid-session onto a recognizer
     *  built without it, and hotwords there is a native exit-255 abort. */
    @Volatile private var streamingBiasingArmed = false
    private var isInitialized = false
    private var language: String = "auto"

    /**
     * Idle-unload timer (TASK-344 / issue #42): the ORT arena under a loaded
     * sherpa session never shrinks (~2.3GB retained after a long clip), and
     * release() provably frees it, so the keep-alive timeout now really
     * unloads this backend when idle. Fires only when no work is in flight.
     */
    private val keepAliveScope =
        // Deliberately hand-built (its Job must be cancellable independently of
        // the shared @ApplicationScope), but carries the CrashReporter handler
        // like every process-lifetime scope (code review 2026-09-03: the keep-alive
        // timer body is uncaught otherwise, and OOM/kill investigations lost these
        // reports). Never cancelled: the timer Job is, resetKeepAliveTimer().
        CoroutineScope(SupervisorJob() + Dispatchers.Default + CrashReporter.handler)
    private val keepAlive = NativeKeepAlive(
        scope = keepAliveScope,
        tag = TAG,
        defaultTimeoutMinutes = PreferencesManager.DEFAULT_KEEP_ALIVE_TIMEOUT,
        onIdleUnload = { runCatching { unload() } },
    ).also {
        // TASK-665: the adaptive idle window: a cold backend unloads after
        // 2 minutes, one that served in the previous window holds to the
        // preference (5 by default). The preference stays the ceiling.
        it.setAdaptiveTimeouts(baseMinutes = 2, warmMinutes = PreferencesManager.DEFAULT_KEEP_ALIVE_TIMEOUT)  // REVIEW CR3: the ceiling comes from timeoutMinutes at restart
    }
    private val onAutoUnloadCallback = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)

    /**
     * Shared tail-pad silence (TASK-340 Fix 1b): chunked transcription used to build a fresh
     * `samples + FloatArray(tail)` copy per chunk; on the STREAMING path (OnlineStream, where
     * multi-feed is legal) a second acceptWaveform of this one shared zero-filled buffer
     * (64KB for 1s at 16kHz) achieves the same final-token flush with no per-chunk allocation.
     * The OFFLINE path must NOT second-feed: OfflineStream aborts the process on a second
     * acceptWaveform (TASK-1033), so it concatenates this buffer into the single feed and
     * deliberately pays the copy. Never write into the returned array.
     */
    private val tailSilence = TailSilenceBuffer()
    private val isStreaming: Boolean get() = BundledCatalog.byId(entryId)?.isStreaming == true

    override suspend fun initialize(context: Context, config: BackendConfig): Result<Unit> {
        val sherpaConfig = config as? BackendConfig.SherpaOnnxConfig
            ?: return Result.failure(IllegalArgumentException("Invalid config type for SherpaBackend"))

        if (isInitialized) {
            Log.w(TAG, "Already initialized, returning success")
            return Result.success(Unit)
        }

        val entry = entry
        val modelDirectory = sherpaConfig.modelDir
        Log.i(TAG, "Initializing '${entry.id}' (${if (entry.isStreaming) "online" else "offline"}," +
            " modelType='${entry.modelType}') with model dir: $modelDirectory")

        val dir = File(modelDirectory)
        if (!dir.exists() || !dir.isDirectory) {
            return Result.failure(TranscriptionException.ModelLoadError("directory not found: $modelDirectory"))
        }

        // Resolve which catalog variant lives in the dir (multi-variant entries) so the
        // file roles and any single-language forcing (Whisper Distil) come from the
        // actual installed variant, not the default.
        val variant = entry.variantForDirName(dir.name)
        val fileNames = variant.files.map { it.name }
        // TASK-479 review F1: heal pins only against the variant that ACTUALLY
        // lives in this dir. variantForDirName falls back to the default on an
        // unknown dir name; hashing the default's pins against a different
        // variant's files would delete a healthy install on any pin refresh.
        val variantMatchesDir = variant.dirName == dir.name

        // Completeness: every catalog file must be present (ONNX via .size sidecar).
        // TASK-885: files ABSENT with no .size sidecar are a true vanish and
        // get the typed healable verdict (delete + re-download; the generic
        // ModelLoadError this used to return wedged the entry until a manual
        // delete). Files a download still owns (present but shorter than the
        // sidecar, or absent WITH the sidecar: the sidecar is written before
        // the body exists) are NOT healable, because deleting the dir
        // mid-download would evaporate the re-download.
        val absent = CatalogModelValidator.missingFiles(dir, fileNames)
        val pending = CatalogModelValidator.filesPendingDownload(dir, fileNames)
        val vanished = absent - pending.toSet()
        if (vanished.isNotEmpty()) {
            return Result.failure(TranscriptionException.MissingModelFiles(
                "files missing in $modelDirectory (re-download from the Models tab): " +
                    vanished.joinToString()
            ))
        }
        if (absent.isNotEmpty() || !CatalogModelValidator.isValidModelDir(dir, fileNames)) {
            return Result.failure(TranscriptionException.ModelLoadError(
                "model files incomplete in $modelDirectory (a download may still be in " +
                    "progress): ${fileNames.joinToString()}"
            ))
        }

        val roles = resolveRoles(variant)
        // Guard against catalog variants whose file names can't resolve a required role
        // (a catalog bug surfaces here at load time, not in the native call).
        val requiredRolesMissing = requiredRoleNames(entry.modelType).filter { role ->
            val value = when (role) {
                "encoder" -> roles.encoder
                "decoder" -> roles.decoder
                "joiner" -> roles.joiner
                "tokens" -> roles.tokens
                "convFrontend" -> roles.convFrontend
                "tokenizerDir" -> roles.tokenizerDir
                else -> null
            }
            value.isNullOrBlank()
        }
        if (requiredRolesMissing.isNotEmpty()) {
            return Result.failure(TranscriptionException.ModelLoadError(
                "catalog entry '${entry.id}' cannot resolve required roles for modelType " +
                    "'${entry.modelType}': $requiredRolesMissing (files=$fileNames)"
            ))
        }

        return withContext(Dispatchers.IO) {
            // TASK-479 / GH #88: content-level validation, first thing on the
            // IO dispatcher (hashing is pure I/O and no caller convention
            // should decide that). The completeness check above catches
            // missing and truncated files; this catches corrupt CONTENT,
            // which the native loader answers with a process abort (at the 1.13.x pin; since the 2.0.0 bump the constructor exception is catchable, #3988)
            // ("Protobuf parsing failed") and every retry re-aborts on the
            // same bytes. Structural checks run for every file; SHA-256 for
            // files the catalog pins. The failed files STAY ON DISK (the
            // verdict must stay repeatable for callers that cannot heal);
            // the orchestrator's heal removes the directory.
            // TASK-660: the verdict is the TYPED
            // [TranscriptionException.CorruptModelFiles] the orchestrator
            // heals on; the abort mechanism this gate exists to prevent lives
            // in that exception's KDoc (the one authoritative home).
            // TASK-482 review: a READ failure is not a corruption verdict -
            // typing it CorruptModelFiles would let the heal delete a healthy
            // dir over a transient IO error. Only real content failures heal.
            // TASK-986: pins healed through the pin-override channel REPLACE the
            // catalog pins here, so a model accepted at download time keeps loading
            // with no network (the load-time pass re-hashes against the catalog pin
            // and would otherwise re-open the GH #187 verdict on a healed dir).
            // PinHeals.init is idempotent. TASK-1226 slice 1: the gate accepts
            // the file's shipped-pin HISTORY after the heal overlay (current
            // pin, then superseded revisions), so an install made on an older
            // shipped pin keeps loading when the catalog re-pins (the 1.19.2
            // transition class); bytes matching no accepted sha still fail.
            // TASK-1226 slice 3: the acceptance store joins the composition
            // additively (a user-accepted revision keeps loading).
            PinHeals.init(context.filesDir)
            com.antivocale.app.data.download.RevisionAcceptanceStore.init(context.filesDir)
            val pinSets =
                if (variantMatchesDir) {
                    ModelDirIntegrity.healedAcceptablePinSets(variant)
                } else {
                    emptyMap()
                }
            val gateVerdict = ModelDirIntegrity.split(
                ModelDirIntegrity.verifyAccepted(dir, pinSets))

            if (gateVerdict.unreadable.isNotEmpty()) {
                val unreadable = gateVerdict.unreadable
                Log.e(TAG, "Model files unreadable in $modelDirectory: " +
                    unreadable.joinToString { "${it.file.name} (${it.reason})" })
                return@withContext Result.failure(TranscriptionException.ModelLoadError(
                    "could not read the model files: " +
                        unreadable.joinToString { "${it.file.name} (${it.reason})" }))
            }
            val corrupt = gateVerdict.corrupt
            if (corrupt.isNotEmpty()) {
                // TASK-660 review F1: the files stay ON DISK so the typed
                // verdict stays REPEATABLE: a direct backend caller that
                // cannot heal (the benchmark) would otherwise strip them, and
                // every later load would fail the completeness check with a
                // generic missing-files error the heal can never fire on. The
                // orchestrator's heal removes the whole directory on the
                // first ordinary load.
                Log.e(TAG, "Corrupt model files in $modelDirectory: " +
                    corrupt.joinToString { "${it.file.name} (${it.reason})" } +
                    " - the orchestrator heal removes the dir for re-download")
                return@withContext Result.failure(TranscriptionException.CorruptModelFiles(
                    "corrupted model files (re-download from the Models tab): " +
                    corrupt.joinToString { it.file.name })
                )
            }
            // Pre-native validation: sherpa-onnx calls exit(255) when the encoder is missing
            // critical metadata, killing the process with no catchable exception. Whisper
            // models carry no vocab_size metadata, so the catalog skips the scan for it.
            if (!entry.flags.skipMetadataCheck) {
                val encoderFile = File(dir, roles.encoder)
                val missingMeta = missingOnnxMetadata(encoderFile, requiredMetadataKeys(entry))
                if (missingMeta.isNotEmpty()) {
                    Log.e(TAG, "Encoder missing required ONNX metadata: $missingMeta")
                    return@withContext Result.failure(TranscriptionException.ModelLoadError(
                        "model file is missing required metadata ($missingMeta). " +
                            "The model may be corrupt or an incompatible export. Try re-downloading it."
                    ))
                }
            }

            // TASK-885 G1: the integrity gate above is deliberately blind to
            // ABSENT files (missing is the completeness layer's job, see
            // ModelDirIntegrity.verify) and it may have hashed ~1GB since the
            // completeness check that opened this attempt, so a file can
            // vanish inside this very window and reach the native open (the
            // 1.14.1 Lenovo crash texture: a listed decoder gone at
            // construction; at the 1.13.x pin that was an uncatchable abort).
            // One last cheap existence pass, no hashing, right before the
            // constructor closes the window for every catalog file. Same
            // rule as the opening check: absent-without-sidecar heals;
            // anything a download owns (sidecar present) stays generic so a
            // concurrent re-download is never deleted out from under its own
            // stream.
            val lateAbsent = CatalogModelValidator.missingFiles(dir, fileNames)
            val latePending = CatalogModelValidator.filesPendingDownload(dir, fileNames)
            val lateVanished = lateAbsent - latePending.toSet()
            if (lateVanished.isNotEmpty()) {
                return@withContext Result.failure(TranscriptionException.MissingModelFiles(
                    "files vanished during load in $modelDirectory " +
                        "(re-download from the Models tab): ${lateVanished.joinToString()}"
                ))
            }
            if (lateAbsent.isNotEmpty()) {
                return@withContext Result.failure(TranscriptionException.ModelLoadError(
                    "model files incomplete in $modelDirectory (a download may still be " +
                        "in progress): ${lateAbsent.joinToString()}"
                ))
            }

            try {
                if (entry.isStreaming) {
                    initOnline(dir, sherpaConfig, entry, variant, roles,
                        biasingScore = preferences.biasingScore.first())
                } else {
                    initOffline(dir, sherpaConfig, entry, variant, roles,
                        hotwordsCsv = PersonalDictionary.promptTerms(
                            preferences.keywordBiasing.first()),
                        biasingScore = preferences.biasingScore.first(),
                        hotwordsTarget = File(context.cacheDir, "hotwords-${entry.id}.txt"))
                }
                modelDir = modelDirectory
                language = sherpaConfig.language.ifBlank { "auto" }
                isInitialized = true
                keepAlive.start()
                Log.i(TAG, "'${entry.id}' initialized successfully")
                Result.success(Unit)
            } catch (e: CancellationException) {
                // TASK-1313: the interface contract (an inner cancellation at
                // the dictionary/biasing reads reaches the cancellation arms,
                // not BACKEND_LOAD_FAILED; an external cancel already escapes
                // at the withContext exit).
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize '${entry.id}'", e)
                Result.failure(TranscriptionException.ModelLoadError(e.message ?: "unknown", e))
            } catch (e: Error) {
                // Catch native errors (UnsatisfiedLinkError, etc.)
                Log.e(TAG, "Native error initializing '${entry.id}'", e)
                Result.failure(TranscriptionException.NativeError(e.message ?: "unknown", e))
            }
        }
    }

    /** Builds the OfflineRecognizer for an offline entry, dispatching on the catalog modelType. */
    private fun initOffline(
        dir: File,
        sherpaConfig: BackendConfig.SherpaOnnxConfig,
        entry: CatalogEntry,
        variant: CatalogVariant,
        roles: Roles,
        /** TASK-994: the dictionary terms joined for the hotwords file, or null
         *  when the dictionary is empty (no biasing, greedy as today). */
        hotwordsCsv: String?,
        /** TASK-994 knob: the user's biasing strength (1.5 default). */
        biasingScore: Float,
        /** Writes the hotwords file OUTSIDE the model dir (the integrity
         *  validator flags short .txt files inside it as corruption). */
        hotwordsTarget: File,
    ) {
        // TASK-994: ONE biasing predicate for the whole function. A desync
        // between the model config's bpeVocab/modelingUnit and the
        // recognizer config's decodingMethod/hotwords would arm one without
        // the other and hotwords would be silently ignored.
        val transducerBiasing = entry.modelType == "nemo_transducer" &&
            hotwordsCsv != null && File(dir, com.antivocale.app.data.BIASING_VOCAB_FILE).isFile
        if (transducerBiasing) {
            // OUTSIDE the model dir: the integrity validator flags short
            // .txt files inside it as corruption and the heal wipes the
            // whole directory. Written at construction (the recognizer is
            // resident), re-written on the next model load when the
            // dictionary changes.
            hotwordsTarget.parentFile?.mkdirs()
            hotwordsTarget.writeText(
                PersonalDictionary.toHotwordsFileLines(hotwordsCsv!!))
            Log.i(TAG, "Transducer biasing ON (${entry.id}): " +
                "${hotwordsCsv.split(", ").size} terms, beam search")
        }
        val modelConfig = when (entry.modelType) {
            "nemo_transducer" -> OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = File(dir, roles.encoder).absolutePath,
                    decoder = File(dir, roles.decoder).absolutePath,
                    joiner = File(dir, requireNotNull(roles.joiner)).absolutePath,
                ),
                tokens = File(dir, requireNotNull(roles.tokens)).absolutePath,
                bpeVocab = if (transducerBiasing) File(dir, com.antivocale.app.data.BIASING_VOCAB_FILE).absolutePath else "",
                modelingUnit = if (transducerBiasing) "bpe" else "",
                modelType = entry.modelType,
                numThreads = sherpaConfig.numThreads,
                debug = false,
                provider = sherpaConfig.provider,
            )
            "whisper" -> OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = File(dir, roles.encoder).absolutePath,
                    decoder = File(dir, roles.decoder).absolutePath,
                    // A single-language variant (Whisper Distil-IT) forces its language.
                    language = forcedLanguage(entry, variant, sherpaConfig.language),
                    task = "transcribe",
                    tailPaddings = entry.flags.whisperTailPaddings,
                    // TASK-928: sherpa computes whisper token timestamps (cross-attention
                    // DTW) only behind this flag, and its default is false: without it
                    // every decode arrives timestamp-less, TimedTokens rejects the
                    // result, and the cue chain degrades to one positional cue per
                    // chunk (no sentence cues, no per-word timing). Exports without
                    // attention outputs stay honest: empty weights yield empty
                    // timestamps and the chain falls back exactly as before.
                    enableTokenTimestamps = true,
                ),
                tokens = File(dir, requireNotNull(roles.tokens)).absolutePath,
                modelType = entry.modelType,
                numThreads = sherpaConfig.numThreads,
                debug = false,
                provider = sherpaConfig.provider,
            )

            "qwen3_asr" -> OfflineModelConfig(
                qwen3Asr = OfflineQwen3AsrModelConfig(
                    convFrontend = File(dir, requireNotNull(roles.convFrontend)).absolutePath,
                    encoder = File(dir, roles.encoder).absolutePath,
                    decoder = File(dir, roles.decoder).absolutePath,
                    tokenizer = File(dir, requireNotNull(roles.tokenizerDir)).absolutePath,
                    maxTotalLen = entry.flags.maxTotalLen,
                    maxNewTokens = entry.flags.maxNewTokens,
                ),
                modelType = entry.modelType,
                numThreads = sherpaConfig.numThreads,
                debug = false,
                provider = sherpaConfig.provider,
            )

            else -> throw IllegalArgumentException("unsupported offline modelType '${entry.modelType}'")
        }

        val recognizerConfig = OfflineRecognizerConfig(
            modelConfig = modelConfig,
            featConfig = com.k2fsa.sherpa.onnx.FeatureConfig(
                sampleRate = 16000,
                featureDim = 80,
            ),
            decodingMethod = if (transducerBiasing) "modified_beam_search" else "greedy_search",
            maxActivePaths = if (transducerBiasing) 4 else 1,
            hotwordsFile = if (transducerBiasing) hotwordsTarget.absolutePath else "",
            hotwordsScore = if (transducerBiasing) biasingScore else 0f,
            blankPenalty = entry.flags.blankPenalty.toFloat(),
        )
        offlineRecognizer = OfflineRecognizer(config = recognizerConfig)
    }

    /** Builds the OnlineRecognizer for a streaming entry (Nemotron online transducer). */
    private fun initOnline(
        dir: File,
        sherpaConfig: BackendConfig.SherpaOnnxConfig,
        entry: CatalogEntry,
        variant: CatalogVariant,
        roles: Roles,
        /** TASK-994 knob: the user's biasing strength (per-stream hotwords
         *  read the config score in the C++ context graph). */
        biasingScore: Float,
    ) {
        // TASK-994 phase 3: the streaming vocab file gates biasing (same
        // shape as the offline transducer's bpe.vocab check; the streaming
        // tokenizer differs from the offline NeMo exports).
        val streamingVocab = File(dir, STREAMING_VOCAB_FILE)
        val streamingBiasing = streamingVocab.isFile
        streamingBiasingArmed = streamingBiasing
        if (streamingBiasing) {
            Log.i(TAG, "Streaming biasing armed (${entry.id}): vocab=${streamingVocab.name}")
        }

        val transducerConfig = OnlineTransducerModelConfig(
            encoder = File(dir, roles.encoder).absolutePath,
            decoder = File(dir, roles.decoder).absolutePath,
            joiner = File(dir, requireNotNull(roles.joiner)).absolutePath,
        )
        val modelConfig = OnlineModelConfig(
            transducer = transducerConfig,
            tokens = File(dir, requireNotNull(roles.tokens)).absolutePath,
            bpeVocab = if (streamingBiasing) streamingVocab.absolutePath else "",
            modelingUnit = if (streamingBiasing) "bpe" else "",
            numThreads = sherpaConfig.numThreads,
            debug = false,
            provider = sherpaConfig.provider,
            modelType = entry.modelType, // Nemotron online: empty modelType (NOT nemo_transducer)
        )
        val recognizerConfig = OnlineRecognizerConfig(
            modelConfig = modelConfig,
            featConfig = com.k2fsa.sherpa.onnx.FeatureConfig(
                sampleRate = 16000,
                featureDim = 80,
            ),
            // TASK-874 (pending device leg): beam beats greedy on Nemotron
            // streaming per the desktop A/B; see STREAMING_DECODING_METHOD.
            decodingMethod = STREAMING_DECODING_METHOD,
            maxActivePaths = STREAMING_MAX_ACTIVE_PATHS,
            // The strength knob applies to per-stream hotwords too (the C++
            // context graph reads the config score); unarmed passes 0.
            hotwordsScore = if (streamingBiasing) biasingScore else 0f,
        )
        onlineRecognizer = OnlineRecognizer(config = recognizerConfig)
    }

    /**
     * A variant with exactly one supported language forces it (Whisper Distil-IT → "it"),
     * overriding any config language the orchestrator resolved (TASK-434: the
     * locale-following default must not loosen single-language forcing).
     */
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal fun forcedLanguage(entry: CatalogEntry, variant: CatalogVariant, configLanguage: String): String {
        val langs = entry.languagesFor(variant)
        return if (langs.size == 1) langs.first() else configLanguage
    }

    override suspend fun transcribeAudio(
        samples: FloatArray,
        sampleRate: Int,
        prompt: String,
    ): Result<TranscriptionResult> {
        if (isStreaming) {
            // Batch interface over the streaming recognizer (same shape as the old Nemotron path).
            return transcribeAudioStreaming(samples, sampleRate, prompt) {}
        }

        // Claim work BEFORE reading the recognizer: withWork claiming first
        // closes the idle-unload race (a timer fire that already reserved the
        // unload still wins, but then this read sees the post-unload null).
        return keepAlive.withWork {
            val rec = offlineRecognizer
                ?: return@withWork Result.failure(TranscriptionException.NotInitialized())
            withContext(Dispatchers.IO) {
            // Release the native OfflineStream on EVERY path (happy, exception, blank-result)
            // so the JNI handle is freed deterministically, not left to GC finalization.
            var stream: OfflineStream? = null
            try {
                decodeResultCatching(TAG) {
                Log.d(TAG, "Transcribing audio: ${samples.size} samples at ${sampleRate}Hz")

                stream = rec.createStream()
                val family = ModelFamily.WHISPER.takeIf { entry.modelType == "whisper" }
                for ((key, value) in offlineStreamOptions(family)) stream.setOption(key, value)
                // TASK-994: Qwen3 biasing is per-stream (hotwords ride the
                // chat-template system prompt; the impl reads the stream
                // option at decode, overriding the construct-time config).
                // Same request-time shape as the whistle engine: a dictionary
                // edit applies to the next decode, no reload.
                // CAPPED: the prompt head shares qwen3's maxTotalLen=1024
                // token budget with the audio, and the native impl silently
                // TRUNCATES AUDIO on overflow (verified in the pinned
                // source); a fat dictionary would degrade every decode with
                // no signal. The cap keeps the head a small fraction.
                if (entry.modelType == "qwen3_asr") {
                    PersonalDictionary.promptTerms(
                        preferences.keywordBiasing.first(), maxChars = QWEN3_HOTWORDS_MAX_CHARS)
                        ?.let { stream.setOption("hotwords", it) }
                }
                // TASK-1033: ONE feed, pad concatenated (see offlineFeed).
                stream.acceptWaveform(
                    offlineFeed(samples, sampleRate, entry.flags.tailPadSeconds, tailSilence),
                    sampleRate)
                // The appended `tailPadSeconds` (catalog flag) of silence.
                // The pad's WER effect on parakeet is VARIANT-DEPENDENT
                // (TASK-715 + the 717 smoothquant arm, DESKTOP numbers):
                // stock-int8 pays 2.5pp for it (0.0065 without, 0.0313
                // with), smoothquant GAINS 0.9pp (0.0476 with, 0.0563
                // without). The flag is entry-level and now applies to
                // stock-int8, the default since 1.14.0: the device A/B of
                // pad-on-stock is THE open follow-up (the desktop numbers
                // were measured before the input-chain fix); if it confirms
                // the 2.5pp cost, the flag must become per-variant. The old
                // "~2% improvement on WhatsApp audio" claim remains
                // unreproduced on either variant. Nemotron's 1.5s lives in
                // the STREAMING path below (OnlineStream: multi-feed is
                // legal there). Gigaam's 1s is unmeasured (its model dir is
                // not on the eval host).
                rec.decode(stream)

                val result = rec.getResult(stream)
                val detectedLang = TranscriptionResult.normalizedDetectedLanguage(result.lang)
                // TASK-816 (TASK-792 option 2): whisper-family decodes
                // truncate a degenerate repetition tail HERE, at the decode
                // boundary, so every downstream consumer (assembly paths,
                // interim partials, firstPass storage, cues) sees clean
                // text. qwen3 decodes get the same guard natively inside
                // sherpa; the other built-ins do not loop (TASK-792
                // scoreboard) and stay ungated via the capability default.
                // On fire the TOKEN channel drops with the tail (see
                // applyDegenerateRepetition): trimmed text next to untrimmed
                // tokens fails the cue builder's exact-match alignment.
                val degenerateTrim =
                    if (trimsDegenerateRepetition) applyDegenerateRepetition(result.text) else null
                val transcription = degenerateTrim?.text ?: result.text

                // GH #92: token timestamps decide whether sentence-level subtitle
                // cues are possible for this model (empty = chunk cues only), and
                // durations.size > 0 is the TDT signal that the 700ms pause split
                // can fire. Deliberately NOT debug-gated: release logcat is the
                // standing field-diagnostic path (F-Droid's CrashReporter is
                // logcat-only), and the sibling per-chunk logs are ungated too.
                Log.d(TAG, "Token timestamps: ${result.timestamps.size} entries" +
                    ", durations=${result.durations.size}" +
                    (result.timestamps.firstOrNull()?.let { ", first=%.2fs".format(it) } ?: "") +
                    (result.timestamps.lastOrNull()?.let { ", last=%.2fs".format(it) } ?: ""))

                Log.d(TAG, "Transcription complete: '${transcription.take(100)}...' (${transcription.length} chars)")

                if (transcription.isBlank()) {
                    // GH #96: a blank decode on a chunked path is a silence
                    // window, not a lost chunk. Returning it as a successful
                    // empty result lets the orchestrator skip it without
                    // counting a failure; the single-chunk (whole-file) path
                    // maps it to NoTranscriptionProduced at its own gate.
                    Result.success(TranscriptionResult(text = ""))
                } else {
                    // Keep the ORIGINAL samples length (not the padded one) for the duration calc.
                    val confidence = TranscriptionResult.computeConfidence(transcription, samples.size, sampleRate)
                    Result.success(TranscriptionResult(
                        text = transcription,
                        confidence = confidence,
                        detectedLanguage = detectedLang,
                        tokens = if (degenerateTrim?.fired == true) emptyList()
                        else TimedTokens.fromRecognizer(result.tokens, result.timestamps, result.durations),
                    ))
                }
                }
            } finally {
                stream?.release()
            }
            }
        }
    }

    override suspend fun transcribeAudioStreaming(
        samples: FloatArray,
        sampleRate: Int,
        prompt: String,
        onPartial: suspend (String) -> Unit,
    ): Result<TranscriptionResult> {
        if (!isStreaming) {
            // Offline entries: no progressive partials; the default batch path.
            return transcribeAudio(samples, sampleRate, prompt)
        }

        return keepAlive.withWork {
            // TASK-789 review T1: unload() resets the language field
            // mid-bracket; capture it with the recognizer local.
            val lang = language
            val rec = onlineRecognizer
                ?: return@withWork Result.failure(TranscriptionException.NotInitialized())
            withContext(Dispatchers.IO) {
            var stream: OnlineStream? = null
            try {
                // TASK-1313: the onPartial callback is the orchestrator's own
                // suspension point inside the fold; a cancellation surfacing
                // there rethrows (see decodeResultCatching).
                decodeResultCatching(TAG) {
                Log.d(TAG, "Transcribing audio: ${samples.size} samples at ${sampleRate}Hz")

                // createStream(String) arg is HOTWORDS/contextual biasing, NOT
                // language. TASK-994 phase 3: the personal dictionary rides
                // the streaming context graph per request (the AAR's
                // createStream(String) IS the hotwords param; desktop flip
                // probe: "Boncompagni" flipped to "Boncompani" with the
                // extracted vocab). GATED ON THE CONSTRUCTION-TIME arming
                // flag, NOT a fresh file stat: the supplement pass can land
                // bpe.vocab mid-session (the dictionary collector), and
                // hotwords on a recognizer built WITHOUT bpeVocab is the
                // native exit-255 abort this file documents elsewhere.
                val streamingHotwords = if (streamingBiasingArmed) {
                    PersonalDictionary.promptTerms(preferences.keywordBiasing.first())
                } else null
                stream = rec.createStream(streamingHotwords ?: "")
                // AC #3: condition the multilingual model on the user's language ("auto" = auto-detect).
                stream.setOption("language", lang)
                // Tail padding: a second acceptWaveform of one shared zero buffer so the
                // streaming encoder gets a complete final chunk to flush trailing tokens,
                // with no per-chunk padded copy (TASK-340 Fix 1b). The original length
                // stays the basis for the duration calc below.
                val tailPadSamples = (entry.flags.tailPadSeconds * sampleRate).toInt()
                stream.acceptWaveform(samples, sampleRate)
                if (tailPadSamples > 0) {
                    stream.acceptWaveform(tailSilence.get(tailPadSamples), sampleRate)
                }

                // Decode loop: drain the recognizer's internal buffer, emitting the growing
                // hypothesis after each pass so the UI can render text progressively.
                var lastEmitted = ""
                while (rec.isReady(stream)) {
                    rec.decode(stream)
                    val partial = rec.getResult(stream).text
                    if (partial.isNotBlank() && partial != lastEmitted) {
                        onPartial(partial)
                        lastEmitted = partial
                    }
                }

                stream.inputFinished()
                // Drain trailing hypotheses after end-of-input (a streaming transducer can hold
                // several final tokens until EOF; a single decode pass may not flush them all).
                while (rec.isReady(stream)) {
                    rec.decode(stream)
                }

                val result = rec.getResult(stream)
                val transcription = result.text
                // TASK-540 probe: whether the online JNI fills timestamps for
                // streaming transducers is unprobed in either direction; empty
                // arrays close the sentence-cue path for streaming models.
                Log.d(TAG, "Online token timestamps: ${result.timestamps.size} entries")

                if (transcription.isNotBlank() && transcription != lastEmitted) {
                    onPartial(transcription)
                }

                Log.d(TAG, "Transcription complete: '${transcription.take(100)}...' (${transcription.length} chars)")

                if (transcription.isBlank()) {
                    // GH #96: a blank decode on a chunked path is a silence
                    // window, not a lost chunk. Returning it as a successful
                    // empty result lets the orchestrator skip it without
                    // counting a failure; the single-chunk (whole-file) path
                    // maps it to NoTranscriptionProduced at its own gate.
                    Result.success(TranscriptionResult(text = ""))
                } else {
                    // OnlineRecognizerResult exposes no confidence/language fields.
                    val confidence = TranscriptionResult.computeConfidence(transcription, samples.size, sampleRate)
                    Result.success(TranscriptionResult(
                        text = transcription,
                        confidence = confidence,
                        detectedLanguage = null,
                        tokens = TimedTokens.fromRecognizer(result.tokens, result.timestamps, FloatArray(0)),
                    ))
                }
                }
            } finally {
                stream?.release()
            }
            }
        }
    }

    override suspend fun generateText(prompt: String): Result<String> {
        return Result.failure(UnsupportedOperationException(
            "Text generation not supported by $entryId backend. Use for audio transcription only."
        ))
    }

    override fun isReady(): Boolean = isInitialized && (offlineRecognizer != null || onlineRecognizer != null)

    override fun isAudioSupported(): Boolean = true

    override fun unload() {
        Log.i(TAG, "Unloading '$entryId' backend")
        keepAlive.stop()
        // TASK-789 (the 1.13.2 FORTIFY crash): a decode may be live inside the
        // beginWork/endWork bracket; releasing the ORT session now would
        // destroy mutexes that decode still holds. State flips immediately
        // and the recognizer FIELDS null now: every transcribe path reads the
        // field into a local AFTER beginWork, so the in-flight decode keeps
        // its local while any work arriving after the flip fails
        // NotInitialized. The captured stale objects release once, at once
        // when idle and otherwise when the bracket drains (requestDrainRelease).
        // Capturing matters because a re-initialize landing on this instance
        // before the drain must not have its fresh recognizer released. May
        // run under the keep-alive monitor (drain fire and idle fire share
        // the discipline); must not call back into NativeKeepAlive beyond
        // the reentrant stop()/requestDrainRelease pattern.
        releaseBackendState()
        val staleOffline = offlineRecognizer
        val staleOnline = onlineRecognizer
        offlineRecognizer = null
        onlineRecognizer = null
        keepAlive.requestDrainRelease {
            staleOffline?.release()
            staleOnline?.release()
        }
        // Notify the manager/UI after the unload is booked; on the drain path
        // the native bytes follow the in-flight decode's return (seconds).
        onAutoUnloadCallback.get()?.invoke()
    }

    /** TASK-789: the unload's non-native half (the flip callers observe). */
    private fun releaseBackendState() {
        modelDir = null
        language = "auto"
        isInitialized = false
    }

    override fun setKeepAliveTimeout(minutes: Int) {
        // TASK-665 review: the orchestrator preference sync must not arm the
        // user-override flag (that would permanently disarm the adaptive pair).
        keepAlive.setTimeoutSystemSync(minutes)
    }

    override fun setOnAutoUnloadCallback(callback: (() -> Unit)?) {
        onAutoUnloadCallback.set(callback)
    }

    override fun getModelPath(): String? = modelDir

    /** TASK-546 AC3: the configured language IS the engine's decode language (streaming reads [language] per stream via setOption; offline bakes it in at init), so residency compares against it. */
    override fun getConfiguredLanguage(): String = language

    /** TASK-644: a native decode is in flight (the transcribe bracket). */
    override fun isBusy(): Boolean = keepAlive.workInFlightCount() > 0
}
/**
 * Lazily-allocated, shared all-zero silence buffer for tail padding (TASK-340 Fix 1b).
 * Sized per request and cached per size. TWO usages, and only one may second-feed:
 * the streaming callers feed it as a second acceptWaveform on an OnlineStream
 * (replacing the per-chunk `samples + silence` full copy), while the offline callers
 * CONCATENATE it into their single feed because sherpa's OfflineStream aborts the
 * process on a second acceptWaveform (TASK-1033); do not "optimize" the offline arm
 * back into a second feed. The buffer must never be written to: callers rely on it
 * staying all zeros.
 */
internal class TailSilenceBuffer {
    // @Volatile: transcribeAudio may run on more than one coroutine when the
    // orchestrator's in-flight chunk limit exceeds 1 (serial in production since
    // TASK-406, but the limit is a test seam); the lazy slots must be visible
    // across coroutines. Contents are never written after allocation (all zeros),
    // so a rare duplicate allocation during a race is harmless; this just makes
    // the cache airtight.
    @Volatile private var oneSecond: FloatArray? = null
    @Volatile private var other: Pair<Int, FloatArray>? = null

    fun get(sampleCount: Int): FloatArray {
        if (sampleCount <= 0) return FloatArray(0)
        if (sampleCount == TAIL_PAD_SECONDS_1 * SAMPLE_RATE_16K) {
            return oneSecond ?: FloatArray(sampleCount).also { oneSecond = it }
        }
        other?.let { (size, buf) -> if (size == sampleCount) return buf }
        return FloatArray(sampleCount).also { other = sampleCount to it }
    }

    private companion object {
        const val SAMPLE_RATE_16K = 16000
        const val TAIL_PAD_SECONDS_1 = 1
    }
}
