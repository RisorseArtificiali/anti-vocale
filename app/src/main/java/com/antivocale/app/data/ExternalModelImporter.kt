package com.antivocale.app.data

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

import com.antivocale.app.transcription.Language
import com.antivocale.app.data.download.DownloadConfig
import com.antivocale.app.data.download.DownloadException
import com.antivocale.app.data.download.DownloadedModelIntegrity
import com.antivocale.app.data.download.details
import com.antivocale.app.data.download.HashVerifier
import com.antivocale.app.data.download.ResumeDownloadHelper
import com.antivocale.app.data.download.downloadWithRetry
import com.antivocale.app.transcription.ModelFamilyDetector
import com.antivocale.app.transcription.ModelFamilySupport
import com.antivocale.app.transcription.SherpaBackend
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import javax.inject.Singleton

/**
 * The import entries the ViewModel drives, as a minimal injectable seam so UI-layer
 * tests can verify argument forwarding without SAF or network machinery (TASK-331 Task 12).
 * Implemented by [ExternalModelImporter] and faked in ModelViewModelExternalImportTest.
 * TASK-513 adds [listTreeFileNames], a listing concern (family detection in
 * the import dialog) that rides along rather than a separate import entry.
 */
interface ExternalModelImportOperations {
    /** TASK-742: register an already-verified local directory as a record.
     *  [displayName] overrides the src-derived name (the bundle's manifest
     *  carries the exporter's name; without it a re-import would rename a
     *  properly named record to the staging directory's name).
     *  [linkedCatalog] (TASK-801) carries the resolved catalog identity for
     *  bundle imports; it is stamped on the record and backfilled onto a
     *  same-pins dedupe match. */
    suspend fun importFromDirectory(
        src: File,
        modelType: String? = null,
        family: ModelFamily = ModelFamily.TRANSDUCER,
        options: Map<String, String> = emptyMap(),
        languages: List<String> = emptyList(),
        streaming: Boolean = false,
        displayName: String? = null,
        linkedCatalog: LinkedCatalogRef? = null,
        licence: String? = null,
    ): ExternalModelRecord

    suspend fun importFromTreeUri(
        context: Context,
        treeUri: Uri,
        modelType: String? = null,
        family: ModelFamily = ModelFamily.TRANSDUCER,
        options: Map<String, String> = emptyMap(),
        languages: List<String> = emptyList(),
        streaming: Boolean = false,
    ): ExternalModelRecord

    suspend fun importFromUrl(
        url: String,
        modelType: String? = null,
        family: ModelFamily = ModelFamily.TRANSDUCER,
        options: Map<String, String> = emptyMap(),
        languages: List<String> = emptyList(),
        streaming: Boolean = false,
        onProgress: ExternalImportProgress = NOOP_PROGRESS,
    ): ExternalModelRecord

    /**
     * The schema-1 carrier for index-picked metadata: a community-catalog
     * entry whose entryUrl is a schema-1 CDN manifest has no entry JSON to
     * drive the record, so the dialog passes the index's own name and licence
     * here; they merge OVER the manifest-derived values. The remaining
     * parameters mirror [importFromUrl] one-to-one so the manual-URL arm
     * (repo imports with an explicit CTC modelType and options) keeps
     * working through the same call; for a schema-1 manifest the index's
     * streaming flag is the ONLY streaming source (the manifest has no such
     * field). Default delegates to [importFromUrl] and drops the metadata,
     * so fakes implementing the interface stay source-compatible; the real
     * importer overrides.
     */
    suspend fun importFromUrlWithMetadata(
        url: String,
        displayName: String?,
        licence: String?,
        modelType: String? = null,
        options: Map<String, String> = emptyMap(),
        family: ModelFamily = ModelFamily.TRANSDUCER,
        languages: List<String> = emptyList(),
        streaming: Boolean = false,
        onProgress: ExternalImportProgress = NOOP_PROGRESS,
    ): ExternalModelRecord =
        importFromUrl(url, modelType, family, options, languages, streaming, onProgress)

    /** TASK-513: file names a SAF tree would import (family detection in the
     *  import dialog). Default unsupported: fakes that never detect need not
     *  implement it; the real importer overrides. */
    suspend fun listTreeFileNames(context: Context, treeUri: Uri): List<String> =
        throw UnsupportedOperationException("listTreeFileNames")

    /** TASK-796 round 3: see the implementation's KDoc. */
    suspend fun bundleZipChildren(context: Context, treeUri: Uri): List<Uri> =
        throw UnsupportedOperationException("bundleZipChildren")
}

/** Per-file download telemetry for URL imports (TASK-398): (fileIndex, fileCount, fileName, bytes, totalBytes). */
typealias ExternalImportProgress = (Int, Int, String, Long, Long) -> Unit

val NOOP_PROGRESS: ExternalImportProgress = { _, _, _, _, _ -> }

/**
 * The single import pipeline for external models (spec: external models platform v2a).
 * Two entries share one core: [importFromTreeUri] (SAF folder picker, the primary v2a
 * path: a SAF tree URI is not a filesystem path, files are copied through
 * ContentResolver) and [importFromDirectory] (direct files, used by tests and tooling).
 *
 * Core steps: role-based copy plan (encoder/decoder/joiner/tokens keywords), unconditional
 * disk pre-flight, clean-replace into an id-fragment directory, copy with streaming
 * SHA-256 pins, pre-native metadata validation BEFORE persisting (a wrong family is an
 * import-time error, never a transcription-time exit(255)), same-hash dedupe, then
 * [ExternalModelStore.add].
 *
 * No @Inject here: the defaulted lambda parameters are invisible to Dagger (the Task-1
 * MissingBinding lesson); constructed via an AppModule @Provides @Singleton provider.
 */
class ExternalModelImporter(
    private val store: ExternalModelStore,
    private val filesRoot: () -> File,
    private val uuid: () -> String = { java.util.UUID.randomUUID().toString().replace("-", "") },
    private val repoListing: HuggingFaceRepoListing = HuggingFaceRepoListing(),
) : ExternalModelImportOperations {

    companion object {
        /**
         * True for catalog-entry JSON urls (repo urls answer false): the ONE
         * classification [importFromUrl] picks between its two entries with,
         * and the TEST_SPI import guard reuses, so a caller-side copy cannot
         * diverge from the dialog path it mirrors (seventh review round).
         */
        fun isCatalogEntryUrl(url: String): Boolean = url.trim().endsWith(".json")

        /** TASK-969: the connection-class retry ladder (5s/15s/30s/45s).
         *  Attempts start at roughly t=0/5/20/50/95s, so the last attempt
         *  clears the observed DNS-churn window (~1min on the RMX3853)
         *  with margin; a 3-rung 5/15/30 ladder's final attempt would
         *  land at t=50s, still INSIDE that window (review finding). The
         *  values ride the [transientDownloadRetryMs] seam in tests, and
         *  the resume machinery continues every attempt from the partial
         *  file where the server honors Range. */
        internal val TRANSIENT_DOWNLOAD_RETRY_MS = longArrayOf(5_000, 15_000, 30_000, 45_000)

        /** TASK-924: moves a verified staging dir into an arbitrary target
         *  the caller has already clean-replaced (the builtin bundle
         *  restore; the same landing discipline [freshTargetDir] applies
         *  under the external root). Rename first; copy as the
         *  cross-volume fallback for a cacheDir to filesDir move that
         *  rename refuses. Returns false, with [target] cleaned, when
         *  neither works. On the companion so the seam interface stays the
         *  import surface it is. */
        fun moveDirInto(src: File, target: File): Boolean {
            if (src.renameTo(target)) return true
            val copied = src.copyRecursively(target, overwrite = true)
            if (!copied) target.deleteRecursively()
            return copied
        }

        /**
         * TASK-900 (GH #160 follow-up): a HuggingFace WEB url for a file
         * (/blob/<rev>/<path>) serves the HTML page, not the file, so an
         * entry link copied from the browser fails the JSON parse with an
         * opaque error. The canonical raw-file form is /resolve/; rewrite
         * just that segment and leave every other url untouched.
         */
        fun canonicalizeEntryUrl(url: String): String {
            val trimmed = url.trim()
            val marker = "/blob/"
            val idx = trimmed.indexOf(marker)
            if (idx < 0) return trimmed
            return trimmed.substring(0, idx) + "/resolve/" + trimmed.substring(idx + marker.length)
        }

        private const val TAG = "ExternalModelImporter"
        internal const val COPY_BUFFER = 64 * 1024

        /** External-data suffixes a split ONNX references inside its protobuf. */
        val SIDECAR_SUFFIXES = listOf("data", "weights")
        val SIDECAR_MARKERS = SIDECAR_SUFFIXES.map { ".onnx.$it".toByteArray(Charsets.US_ASCII) }
        const val SIDECAR_MAX_NAME = 256
    }

    /** One importable source file, from either the filesystem or SAF. */
    private interface SourceFile {
        val name: String
        val size: Long
        fun open(): InputStream
    }

    private class FileSource(private val file: File) : SourceFile {
        override val name: String get() = file.name
        override val size: Long get() = file.length()
        override fun open(): InputStream = file.inputStream()
    }

    private class SafSource(
        private val document: DocumentFile,
        private val resolver: android.content.ContentResolver,
    ) : SourceFile {
        override val name: String get() = document.name ?: ""
        override val size: Long get() = document.length()
        override fun open(): InputStream =
            resolver.openInputStream(document.uri)
                ?: throw IllegalArgumentException("Cannot open ${document.uri}")
    }

    /**
     * Maps source file names to canonical role names. The keyword logic lives in the
     * family support table ([ModelFamilySupport.forFamily], single definition shared
     * with the engine); this delegate keeps the import call sites unchanged.
     */
/**
 * The role plan PLUS the optional hotwords vocab when the source declares
 * it (TRANSDUCER only). The vocab rides the BUILDER, not a per-site
 * augmentation: a future import path forgetting a call was exactly the
 * dropped-file bug this folds shut (the manifest's bpe.vocab pin was
 * accepted at parse and silently never landed in the record dir).
 */
internal fun buildCopyPlan(files: List<String>, family: ModelFamily = ModelFamily.TRANSDUCER): Map<String, String>? {
    val plan = ModelFamilySupport.forFamily(family).buildCopyPlan(files) ?: return null
    if (family != ModelFamily.TRANSDUCER) return plan
    return files.firstOrNull { it.equals(BIASING_VOCAB_FILE, ignoreCase = true) }
        ?.let { plan + (BIASING_VOCAB_FILE to it) }
        ?: plan
}

    /** Human spelling of a family for diagnostic messages ("SenseVoice" and
     *  "CTC", not the raw "SENSE_VOICE" enum name; the UI layer's
     *  familyLabel is a composable and stays there). */
    private fun familyDisplayName(family: ModelFamily): String =
        if (family == ModelFamily.CTC) "CTC"
        else family.name.lowercase().split('_').joinToString("") { it.replaceFirstChar { c -> c.uppercase() } }

    /** Family-named role-set error shared by the local and URL planning sites. When
     *  the set matches another family's shape, the error says so and names the
     *  candidates (TASK-513, GH #93: a Canary set must not fail as "missing
     *  TRANSDUCER files" with no hint that the family is the wrong knob). The
     *  hint is suppressed when the family the user already picked is among
     *  the detected candidates: there it would only restate their own pick
     *  (the truncated-set chooser route ends exactly there). */
    private fun missingRolesError(family: ModelFamily, names: List<String>): IllegalArgumentException {
        val detected = when (val d = ModelFamilyDetector.detect(names)) {
            is ModelFamilyDetector.Result.Ambiguous ->
                if (family in d.candidates) null
                else d.candidates.joinToString(" or ") { familyDisplayName(it) }
            is ModelFamilyDetector.Result.Detected -> familyDisplayName(d.family)
            ModelFamilyDetector.Result.Unknown -> null
        }
        val looksLike = detected?.let { " The files look like a $it model: pick the $it family and retry." }.orEmpty()
        return IllegalArgumentException(
            "missing required files for ${familyDisplayName(family)} (${ModelFamilySupport.forFamily(family).requiredRolesFor(names).joinToString("/")}); found: $names.$looksLike")
    }

    /**
     * Family-aware modelType resolution via the shared table
     * ([ModelFamilySupport.defaultModelType]): TRANSDUCER defaults to
     * "nemo_transducer", WHISPER/SENSE_VOICE/CANARY/MOONSHINE/DOLPHIN to "", and CTC has no safe
     * default (it selects the sherpa config subtype) so it must be passed
     * explicitly.
     *
     * An EXPLICIT modelType is validated against the family HERE (seventh
     * review round): this is the one record-creation path every funnel
     * (dialog, SAF, directory, catalog, TEST_SPI) converges on, and an
     * incoherent pair would otherwise persist and native-exit exit(255) at
     * first load with no import-time defense. The debug SPI carries its own
     * copy of the check only because its tests stub this importer with a fake.
     */
    private fun resolveModelType(modelType: String?, family: ModelFamily, streaming: Boolean = false): String {
        // TASK-1000: a streaming transducer with no explicit modelType gets ''
        // (the OnlineRecognizer convention), NOT the offline 'nemo_transducer'
        // default. The backend routes on record.streaming, but the RECORD's
        // modelType must stay consistent with that routing or metadata
        // validation sees an offline label on a streaming model.
        if (streaming && modelType == null && family == ModelFamily.TRANSDUCER) return ""
        val resolved = modelType ?: ModelFamilySupport.defaultModelType(family)
            ?: throw IllegalArgumentException(ModelFamilySupport.CTC_MODEL_TYPE_REQUIRED)
        if (modelType != null && !ModelFamilySupport.isValidModelType(family, resolved)) {
            throw IllegalArgumentException(
                "model_type '$modelType' is not valid for ${family.name}; " +
                    "this family accepts: ${ModelFamilySupport.validModelTypes(family).joinToString("/")}")
        }
        return resolved
    }

    /**
     * Folder and repo-URL imports carry no streaming declaration (only entry
     * JSON can), so a streaming zipformer would default to nemo_transducer and
     * fail the NeMo metadata gate. When neither streaming nor a modelType was
     * declared for a TRANSDUCER, [registerImported] probes the landed encoder
     * graph instead. An explicit modelType keeps its meaning, exactly as it
     * does for a declared-streaming import in [resolveModelType].
     */
    private fun shouldProbeStreaming(modelType: String?, family: ModelFamily, streaming: Boolean): Boolean =
        !streaming && modelType == null && family == ModelFamily.TRANSDUCER

    /**
     * ONNX split-file sidecars (AC #9): a sibling `<source>.data` (or `.weights`)
     * external-data file of any planned `.onnx` source joins the plan as an extra
     * entry. It is copied and pinned like a role but is NOT a role (the family
     * [ModelFamilySupport.requiredRoles] sets are unchanged): it keeps its source
     * base name so the runtime resolves it by co-location with the model file the
     * ONNX protobuf itself references.
     */
    private fun withSidecars(plan: Map<String, String>, names: List<String>): Map<String, String> {
        val result = LinkedHashMap(plan)
        for (sourceName in plan.values) {
            if (!sourceName.endsWith(".onnx")) continue
            for (suffix in SIDECAR_SUFFIXES) {
                val sidecar = "$sourceName.$suffix"
                if (names.contains(sidecar) && !result.containsKey(sidecar)) result[sidecar] = sidecar
            }
        }
        return result
    }

    /**
     * Split-ONNX completeness, shared by the local and download cores: an
     * external-data reference inside a copied `.onnx` whose sidecar is not part
     * of the planned file set would only surface as an engine-load failure, so
     * reject it at import time, loud and named. [declaredNames] are the
     * canonical names the import actually produced.
     */
    private fun checkSidecars(displayName: String, referenced: Set<String>, declaredNames: Set<String>) {
        val missing = referenced.filterNot { it in declaredNames }
        if (missing.isNotEmpty()) {
            throw IllegalArgumentException(
                "$displayName references split-ONNX sidecar(s) ${missing.joinToString()} " +
                    "that the import set does not include; declare them in the file list")
        }
    }

    /** The SAF tree's file children, one definition for the detection
     *  listing and the import itself (TASK-513; the import re-lists rather
     *  than reuse a stale detection pass: the user can sit on the chooser). */
    private fun treeChildren(context: Context, treeUri: Uri): Pair<DocumentFile, List<DocumentFile>> {
        val tree = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IllegalArgumentException("Cannot open the selected folder")
        return tree to tree.listFiles().filter { it.isFile }
    }

    override suspend fun listTreeFileNames(context: Context, treeUri: Uri): List<String> =
        treeChildren(context, treeUri).second.mapNotNull { it.name }

    /**
     * TASK-796 round 3: the picked folder's bundle candidates, on IO with
     * the [treeChildren] isFile filter (a directory named *.zip must not
     * count). Returns the candidate URIs in provider order; the caller
     * applies the exactly-one rule.
     */
    override suspend fun bundleZipChildren(context: Context, treeUri: Uri): List<Uri> =
        withContext(Dispatchers.IO) {
            treeChildren(context, treeUri).second
                .filter { it.name?.endsWith(".zip", ignoreCase = true) == true }
                .map { it.uri }
        }

    /** SAF folder import: the primary v2a entry point. */
    override suspend fun importFromTreeUri(
        context: Context,
        treeUri: Uri,
        modelType: String?,
        family: ModelFamily,
        options: Map<String, String>,
        languages: List<String>,
        streaming: Boolean,
    ): ExternalModelRecord {
        val (tree, files) = treeChildren(context, treeUri)
        val children = files.map { SafSource(it, context.contentResolver) }
        val displayName = tree.name ?: "imported-model"
        return importCore(children, modelType, displayName, family, options, languages, streaming)
    }

    /** Direct-file import: the TASK-742 bundle registration and tests.
     *  The Task 9 migration does NOT use this (it hand-computes pins over
     *  the already-copied TASK-313 directory). The displayName override
     *  carries the bundle manifest's name so a re-import never renames a
     *  properly named record to the staging dir's name. */
    override suspend fun importFromDirectory(
        src: File,
        modelType: String?,
        family: ModelFamily,
        options: Map<String, String>,
        languages: List<String>,
        streaming: Boolean,
        displayName: String?,
        linkedCatalog: LinkedCatalogRef?,
        licence: String?,
    ): ExternalModelRecord {
        val children = src.listFiles()?.filter { it.isFile }?.map(::FileSource) ?: emptyList()
        return importCore(children, modelType, displayName ?: src.name, family, options, languages,
            streaming, linkedCatalog, licence)
    }

    /**
     * HuggingFace repo import (plan Task 8): file names map to canonical roles via
     * [buildCopyPlan] so downloads land under canonical names; LFS files carry a
     * server-side sha256 pin, plain files get a computed trust-on-first-use pin.
     */
    suspend fun importFromHuggingFaceRepo(
        repoUrl: String,
        modelType: String? = null,
        family: ModelFamily = ModelFamily.TRANSDUCER,
        options: Map<String, String> = emptyMap(),
        languages: List<String> = emptyList(),
        streaming: Boolean = false,
        onProgress: ExternalImportProgress = NOOP_PROGRESS,
    ): ExternalModelRecord {
        val repoId = HuggingFaceRepoListing.parseRepoId(repoUrl)
            ?: throw IllegalArgumentException("not a HuggingFace repository URL: $repoUrl")
        val files = repoListing.listFiles(repoId)
        val names = files.map { it.name }
        val plan = withSidecars(
            buildCopyPlan(names, family) ?: throw missingRolesError(family, names),
            names)
        val triples = plan.map { (canonical, sourceName) ->
            val source = files.first { it.name == sourceName }
            val url = repoListing.resolveUrl(repoId, source.repoPath)
            when (source) {
                is HuggingFaceRepoListing.HfFile.Lfs -> DownloadTriple(url, canonical, source.sha256, source.size)
                is HuggingFaceRepoListing.HfFile.Plain -> DownloadTriple(url, canonical, null, source.size)
            }
        }
        return downloadCore(
            triples, resolveModelType(modelType, family, streaming), repoId.substringAfter('/'),
            ExternalModelSource.URL, repoUrl, family, options, languages, streaming,
            licence = null, onProgress = onProgress,
            probeStreaming = shouldProbeStreaming(modelType, family, streaming))
    }

    /**
     * Catalog-entry JSON import (or, sniffed, a schema-1 CDN manifest): every
     * file must carry a sha256 pin (hashless entries rejected). The record is
     * driven by the fetched document (family, modelType, languages, options,
     * licence). The sniff gates INSIDE this arm, not beside it: both fritter's
     * manifest.json and sabich's latest.json end in ".json", so the url
     * classification is unchanged and only the fetched text decides the
     * dialect ([ExternalManifestV1.sniff]).
     */
    suspend fun importFromEntryJson(
        entryUrl: String,
        displayName: String? = null,
        licence: String? = null,
        family: ModelFamily = ModelFamily.TRANSDUCER,
        languages: List<String> = emptyList(),
        streaming: Boolean = false,
        options: Map<String, String> = emptyMap(),
        onProgress: ExternalImportProgress = NOOP_PROGRESS,
    ): ExternalModelRecord {
        val text = repoListing.fetchText(entryUrl)
        val entry = if (ExternalManifestV1.sniff(text)) {
            ExternalManifestV1.synthesize(
                text, entryUrl,
                overrideName = displayName,
                overrideFamily = family.takeIf { it != ModelFamily.TRANSDUCER },
                overrideLanguages = languages,
                overrideLicence = licence,
                overrideStreaming = streaming,
                overrideOptions = options,
            )
        } else {
            ExternalModelEntryJson.parse(text)
                // Legacy arm, same merge semantics as the sniff arm: the
                // index-picked metadata fills what the document does not
                // declare (name, licence) and the streaming flag ORs with the
                // entry's own. The streaming-requires-TRANSDUCER guard the
                // entry parser and the synthesis both enforce also applies to
                // the OR result, so an index flag cannot smuggle streaming
                // onto a non-transducer legacy entry.
                .let {
                    if (streaming && it.family != ModelFamily.TRANSDUCER) {
                        throw IllegalArgumentException(
                            "entry '${it.name}': streaming=true is only supported for the TRANSDUCER family")
                    }
                    val mergedStreaming = it.streaming || streaming
                    it.copy(
                        name = displayName ?: it.name,
                        licence = licence ?: it.licence,
                        // Caller-declared options win over the entry's own
                        // (mirroring the name/licence merge semantics).
                        options = it.options + options,
                        streaming = mergedStreaming,
                        // A merge that flips streaming on MUST also clear the
                        // modelType (mirroring the synthesis arm): a record
                        // with streaming=true and modelType nemo_transducer
                        // over an offline NeMo graph is the TASK-720
                        // process-abort class.
                        modelType = if (mergedStreaming) "" else it.modelType,
                    )
                }
        }
        val plan = buildCopyPlan(entry.files.map { it.name }, entry.family)
            ?: throw missingRolesError(entry.family, entry.files.map { it.name })
        val byName = entry.files.associateBy { it.name }
        val triples = withSidecars(plan, entry.files.map { it.name })
            .map { (canonical, sourceName) ->
            val f = byName[sourceName]
                // The map cannot contain a name absent from the entry's file list
                // (withSidecars only plans declared names), but a silent drop here
                // would surface as an engine-load failure instead of an import
                // error, so the invariant is enforced loudly.
                ?: throw IllegalArgumentException(
                    "entry ${entry.name} does not list the planned file $sourceName")
            DownloadTriple(f.url, canonical, f.sha256, f.size)
        }
        return downloadCore(
            triples, entry.modelType, entry.name, ExternalModelSource.URL, entryUrl,
            entry.family, entry.options, entry.languages, entry.streaming,
            entry.licence, onProgress)
    }

    /**
     * URL import: classifies the url via [isCatalogEntryUrl] (a HuggingFace
     * repo URL, or a catalog-entry JSON url) and delegates to the matching
     * entry. The classification lives in this file, next to the two entries
     * it picks between, so callers pass the url through. The
     * family/options/languages parameters apply to repo imports only: entry
     * JSON is driven by the entry itself.
     */
    override suspend fun importFromUrl(
        url: String,
        modelType: String?,
        family: ModelFamily,
        options: Map<String, String>,
        languages: List<String>,
        streaming: Boolean,
        onProgress: ExternalImportProgress,
    ): ExternalModelRecord =
        if (isCatalogEntryUrl(url)) {
            importFromEntryJson(canonicalizeEntryUrl(url), onProgress = onProgress)
        } else if (HuggingFaceRepoListing.parseRepoId(url) != null) {
            importFromHuggingFaceRepo(url, modelType, family, options, languages, streaming, onProgress)
        } else {
            // A stray URL must fail classification loudly here; falling through to
            // the entry-JSON parse would surface as a raw JSON error instead.
            throw IllegalArgumentException(
                "unsupported URL: $url (expected a HuggingFace repository URL " +
                    "such as https://huggingface.co/<owner>/<repo>, or a catalog-entry .json URL)")
        }

    /** The real metadata carrier (see the interface KDoc): a schema-1 manifest
     *  import merges the index's name, licence, and streaming flag over the
     *  manifest values; every other url keeps [importFromUrl]'s exact behavior. */
    override suspend fun importFromUrlWithMetadata(
        url: String,
        displayName: String?,
        licence: String?,
        modelType: String?,
        options: Map<String, String>,
        family: ModelFamily,
        languages: List<String>,
        streaming: Boolean,
        onProgress: ExternalImportProgress,
    ): ExternalModelRecord {
        if (!isCatalogEntryUrl(url)) {
            return importFromUrl(url, modelType, family, options, languages, streaming, onProgress)
        }
        return importFromEntryJson(
            canonicalizeEntryUrl(url),
            displayName = displayName,
            licence = licence,
            family = family,
            languages = languages,
            streaming = streaming,
            options = options,
            onProgress = onProgress,
        )
    }

    private suspend fun importCore(
        children: List<SourceFile>,
        modelType: String?,
        displayName: String,
        family: ModelFamily,
        options: Map<String, String>,
        languages: List<String>,
        streaming: Boolean = false,
        linkedCatalog: LinkedCatalogRef? = null,
        licence: String? = null,
    ): ExternalModelRecord {
        val resolvedModelType = resolveModelType(modelType, family, streaming)
        // 1. Copy plan by role, plus any ONNX split-file sidecars.
        val names = children.map { it.name }
        val plan = withSidecars(
            buildCopyPlan(names, family) ?: throw missingRolesError(family, names),
            names)

        // 2. Unconditional disk pre-flight (spec binding): the import doubles disk usage.
        val root = filesRoot()
        val totalBytes = plan.values.sumOf { sourceName -> children.first { it.name == sourceName }.size }
        requireDiskSpace(root, totalBytes)

        // 3. Id-fragment target dir, clean-replace on collision (TASK-313 lesson).
        val targetDir = freshTargetDir(root, displayName)

        return importCleaningUpOnFailure(targetDir) {
            // 4. Copy with streaming SHA-256 pins; the split-ONNX sidecar scan
            // rides the SAME streamed chunks (no second full read of the big
            // file). A sidecar absent from the plan fails here, not at engine
            // load.
            val pins = HashMap<String, FilePin>()
            for ((canonical, sourceName) in plan) {
                val source = children.first { it.name == sourceName }
                val digest = MessageDigest.getInstance("SHA-256")
                val scanner = if (canonical.endsWith(".onnx")) SidecarReferenceScanner() else null
                File(targetDir, canonical).outputStream().use { out ->
                    source.open().use { input ->
                        val buffer = ByteArray(COPY_BUFFER)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            digest.update(buffer, 0, read)
                            scanner?.feed(buffer, read)
                            out.write(buffer, 0, read)
                        }
                    }
                }
                pins[canonical] = FilePin(digest.digest().joinToString("") { "%02x".format(it) }, verified = true)
                scanner?.let { checkSidecars(displayName, it.names(), plan.keys) }
            }

            registerImported(targetDir, pins, family, resolvedModelType, options, languages,
                ExternalModelSource.LOCAL, null, displayName, streaming, linkedCatalog, licence,
                probeStreaming = shouldProbeStreaming(modelType, family, streaming))
        }
    }

    /** One downloadable file: source url, canonical destination, optional server-side pin, mandatory size (feeds the disk pre-flight). */
    internal data class DownloadTriple(val url: String, val canonicalName: String, val sha256: String?, val size: Long)

    /**
     * Shared download core for the URL entries (plan Task 8): canonical-name landing,
     * unconditional pre-flight over known sizes, resumable per-file download
     * ([com.antivocale.app.data.download.ResumeDownloadHelper]), sha256 verification
     * when a pin exists and a computed trust-on-first-use pin when not, then the same
     * registration tail as the local entry (metadata validation, dedupe, store.add).
     */
    private suspend fun downloadCore(
        triples: List<DownloadTriple>,
        modelType: String,
        displayName: String,
        source: ExternalModelSource,
        sourceUrl: String?,
        family: ModelFamily = ModelFamily.TRANSDUCER,
        options: Map<String, String> = emptyMap(),
        languages: List<String> = emptyList(),
        streaming: Boolean = false,
        licence: String? = null,
        onProgress: ExternalImportProgress = NOOP_PROGRESS,
        probeStreaming: Boolean = false,
    ): ExternalModelRecord {
        val root = filesRoot()
        // Unconditional pre-flight (spec binding): callers must supply sizes (the HF
        // listing always has them; entry JSON rejects sizeless files at parse time).
        val unknownSizes = triples.filter { it.size <= 0L }
        require(unknownSizes.isEmpty()) {
            "cannot pre-flight disk space: no size for ${unknownSizes.joinToString { it.canonicalName }}"
        }
        requireDiskSpace(root, triples.sumOf { it.size })
        val targetDir = freshTargetDir(root, displayName)
        val declaredNames = triples.map { it.canonicalName }.toSet()

        // TASK-971: captured ONCE in the suspend body; the progress lambda
        // below is a plain (non-suspend) callback inside a blocking loop,
        // so this is the handle it uses to make cancellation prompt.
        val downloadJob = currentCoroutineContext().job
        return importCleaningUpOnFailure(targetDir) {
            val pins = HashMap<String, FilePin>()
            for ((fileIndex, triple) in triples.withIndex()) {
                val target = File(targetDir, triple.canonicalName)
                // TASK-969: the connection-level retry rides the SHARED
                // ladder (downloadWithRetry) with this caller's strict
                // taxonomy and a fixed 5s/15s/30s/45s backoff; the resume
                // machinery makes every attempt continue from the partial
                // file WHERE THE SERVER HONORS Range (a 200 answer to the
                // Range request restarts from byte 0; correct, but the
                // seconds-not-gigabytes promise is conditional on the
                // server, review finding), so a DNS-churn window or a CDN
                // reset costs seconds, not the whole download. The typed
                // failures unbox INSIDE the call (the helper boxes them in
                // its Result; unwrapping outside would hide them from the
                // ladder - caught by the e2e test).
                val file = downloadWithRetry(
                    DownloadConfig(
                        url = triple.url,
                        tempFile = target,
                        targetFile = target,
                        estimatedSizeBytes = triple.size,
                    ),
                    tag = "ExternalModelImporter",
                    onProgress = { bytes, total, _ ->
                        // TASK-971: the download loop is a blocking read/write
                        // cycle with no suspension points; the throttled
                        // progress callback (~1/s) is the one place a cancel
                        // can take effect promptly, so the cooperative cancel
                        // of the repair's service surfaces HERE instead of at
                        // the end of a multi-GB file.
                        if (downloadJob.isCancelled) {
                            throw kotlinx.coroutines.CancellationException(
                                "repair cancelled during download")
                        }
                        onProgress(fileIndex, triples.size, triple.canonicalName, bytes, total)
                    },
                    delaysMs = transientDownloadRetryMs,
                    isRetryable = { it is DownloadException && isTransientDownloadFailure(it) },
                ).getOrThrow()
                // The resume machinery leaves a .size sidecar next to the target; model
                // directories must stay clean (the engine walks them for size and users
                // browse them), so drop it once the file is complete and verified.
                ResumeDownloadHelper.sizeSidecar(target).delete()
                // Split-ONNX completeness rides the hash-verification pass (the
                // same streamed chunks feed the sidecar scanner): an
                // external-data reference inside a downloaded .onnx whose sidecar
                // is not part of the download set would only surface as an
                // engine-load failure, so reject it here, loud and named.
                val scanner = if (triple.canonicalName.endsWith(".onnx")) SidecarReferenceScanner() else null
                val actual = HashVerifier.sha256(file) { chunk, len -> scanner?.feed(chunk, len) }
                val pin = when (triple.sha256) {
                    null -> FilePin(actual, verified = false)  // TOFU: computed on first download
                    else -> {
                        if (!actual.equals(triple.sha256, ignoreCase = true)) {
                            throw IllegalArgumentException(
                                "integrity check failed for ${triple.canonicalName}: " +
                                    "expected ${triple.sha256}, got $actual")
                        }
                        FilePin(actual, verified = true)
                    }
                }
                pins[triple.canonicalName] = pin
                scanner?.let { checkSidecars(displayName, it.names(), declaredNames) }
            }

            registerImported(targetDir, pins, family, modelType, options, languages, source, sourceUrl, displayName, streaming,
                licence = licence, probeStreaming = probeStreaming)
        }
    }

    /**
     * TASK-969: the retry seam (the catchUpDelayMs precedent): the live
     * ladder is [TRANSIENT_DOWNLOAD_RETRY_MS]; tests shrink it to keep the
     * suite fast. Volatile because the repair service reads the importer
     * from IO threads. Passed to the shared downloadWithRetry as its
     * delaysMs (attempts = ladder size + 1). Copy-on-init: a test's
     * element-level write must never reach the companion's shared array
     * (review finding).
     */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var transientDownloadRetryMs: LongArray = TRANSIENT_DOWNLOAD_RETRY_MS.copyOf()

    /**
     * The retryable half of the download error taxonomy, handed to the
     * shared ladder as its isRetryable filter: network-shaped failures and
     * the server-side transient codes (the connect/read phases box their
     * IOExceptions as NetworkError since this task, so this arm is the DNS
     * churn, timeout, and reset shapes). 429 rides the ladder (rate limits
     * clear); other 4xx do not (the bytes are simply not there; aligned
     * with the TASK-973 dead-source classifier, which also refuses to
     * retire a source on these). A raw non-Download exception is not
     * retryable either: after the boxing, one of those is not a
     * connection shape.
     */
    @androidx.annotation.VisibleForTesting
    internal fun isTransientDownloadFailure(e: DownloadException): Boolean =
        when (e) {
            is DownloadException.NetworkError -> true
            is DownloadException.HttpError ->
                e.statusCode == 429 || e.statusCode >= 500
            else -> false
        }

    /** Shared registration tail: metadata validation, same-hash dedupe, store.add. */
    private suspend fun registerImported(
        targetDir: File,
        pins: Map<String, FilePin>,
        family: ModelFamily,
        modelType: String,
        options: Map<String, String>,
        languages: List<String>,
        source: ExternalModelSource,
        sourceUrl: String?,
        displayName: String,
        streaming: Boolean = false,
        linkedCatalog: LinkedCatalogRef? = null,
        licence: String? = null,
        probeStreaming: Boolean = false,
    ): ExternalModelRecord {
        val support = ModelFamilySupport.forFamily(family)
        val metadataFile = File(targetDir, support.metadataFileRole())
        // The streaming probe (see [shouldProbeStreaming]): the one site both
        // the folder core and the download core reach with the encoder on
        // disk. A probed-streaming graph re-resolves exactly as a declared
        // streaming import does (streaming=true, modelType ""), BEFORE the
        // metadata gate picks its keys; offline or undeterminable graphs
        // keep the caller's values.
        val probedStreaming = probeStreaming &&
            SherpaBackend.zipformerGraphIsStreaming(metadataFile) == true
        val effectiveStreaming = streaming || probedStreaming
        val effectiveModelType = if (probedStreaming) resolveModelType(null, family, streaming = true) else modelType
        // Pre-native metadata validation BEFORE persisting: a wrong family is an
        // import-time error, never a transcription-time exit(255). Both the checked
        // file and the required keys are family-routed ([ModelFamilySupport]); the
        // value-aware [ModelFamilySupport.validateImportedModel] call is mandatory
        // alongside the key-presence check, otherwise a generic-name transducer set
        // imported as WHISPER passes (NeMo transducer encoders also carry a
        // model_type key; only the VALUE discriminates them).
        val (missingMeta, metadataValue) = SherpaBackend.missingOnnxMetadataAndValue(
            metadataFile, support.metadataKeys(effectiveModelType), support.valueMetadataKey())
        if (missingMeta.isNotEmpty()) {
            // TASK-481: the family's cure (for transducer: which exports are
            // known good and why k2/streaming ones fail) rides the EARLIEST
            // failure, import time, not only the load-time echo.
            val guidance = support.metadataFailureGuidance()?.let { " $it." } ?: ""
            throw IllegalArgumentException(
                "the ${support.metadataFileRole()} is missing required ONNX metadata ($missingMeta): " +
                    "the files may be corrupt, an incompatible export, or the wrong family.$guidance")
        }
        support.validateImportedModel(metadataValue)

        // TASK-1119: the family table decides the FeatureConfig's mel bands at
        // engine time, so an export whose feat_dim disagrees would only surface
        // later as a native load failure or a garbage decode (GH #68 class).
        // Reject it named, here. Exports without the key fail open: not every
        // writer declares feat_dim, and the key-presence gate above already
        // covers the metadata the family actually requires.
        // TASK-1146 (review round, verified against the sherpa v2.0.2 source
        // at the pinned srclib): the nemo_transducer subtype is exempt from
        // the family comparison because sherpa's nemo PostInit honors any
        // declared feat_dim > 0 and then, for the is_giga_am class, FORCES
        // the 64-bin GigaAM front-end (the full mechanism lives on
        // SherpaBackend.IS_GIGA_AM_METADATA_KEY's KDoc; the catalog's
        // gigaam-v4 entry, feat_dim=64, was a regression casualty of this
        // probe). Non-nemo subtypes keep the full comparison: their loaders
        // read neither is_giga_am nor the encoder's feat_dim, so the family
        // bands we pass are what actually runs there. A PRESENT but
        // unparseable feat_dim is a corrupt export and dies HERE (the
        // missing-key fail-open does not extend to garbage values); a
        // non-positive declared feat_dim is the same corruption on the nemo
        // path where sherpa would ignore it and run our (mismatched) config.
        SherpaBackend.onnxMetadataValue(metadataFile, SherpaBackend.FEAT_DIM_METADATA_KEY)?.let { raw ->
            val declaredDim = raw.trim().toIntOrNull()
            if (declaredDim == null) {
                throw IllegalArgumentException(
                    "the ${support.metadataFileRole()} declares an unparseable feat_dim (${raw.trim()}): " +
                        "the export is corrupt or hand-edited; re-export it or fix the metadata.")
            }
            val nemoSubtype = effectiveModelType == "nemo_transducer"
            if (nemoSubtype && declaredDim > 0) return@let
            if (declaredDim != support.featureDim) {
                throw IllegalArgumentException(
                    "the ${support.metadataFileRole()} declares feat_dim=$declaredDim, but the $family family expects " +
                        "${support.featureDim}-band features: decoding would fail to load or produce garbage. " +
                        "Re-export the model with the family's feature dimension, or import it under the matching family.")
            }
        }
        // TASK-1146 (review finding 1): is_giga_am is ONLY meaningful on the
        // nemo subtype, and sherpa's metadata macro EXITS the process on a
        // negative or (strictly) non-integer value, so a present-but-bad
        // value must die at import, never at the first transcription.
        if (effectiveModelType == "nemo_transducer") {
            SherpaBackend.onnxMetadataValue(metadataFile, SherpaBackend.IS_GIGA_AM_METADATA_KEY)?.let { raw ->
                val v = raw.trim().toIntOrNull()
                if (v == null || v < 0) {
                    throw IllegalArgumentException(
                        "the ${support.metadataFileRole()} declares is_giga_am='${raw.trim()}' " +
                            "(unparseable or negative): sherpa aborts the process at load for that value; " +
                            "re-export the model or fix the metadata.")
                }
            }
        }

        // TASK-720: streaming flag vs the actual encoder graph (family-routed;
        // plain zipformers; a NeMo export fails open inside the gate, its
        // model_type value starts with "EncDec"). The wrong combination aborts
        // the process at first decode, so it dies HERE instead. The metadata
        // scan above short-circuited without reading for this modelType; the
        // gate's own model_type and graph probes are bounded head+tail reads.
        support.streamingFlagMismatch(metadataFile, effectiveStreaming)
            ?.let { throw IllegalArgumentException(it) }

        // TASK-304: cheap header/magic integrity at registration, before the
        // record persists: a wrong or truncated file becomes an import-time
        // error in milliseconds (the same gate the catalog download path
        // already runs) instead of a slow native-load failure later.
        val integrityFindings = DownloadedModelIntegrity.validate(targetDir)
        if (integrityFindings.isNotEmpty()) {
            // TASK-482 review: a READ failure (listFiles null, transient IO)
            // must NOT run the import-cleanup delete on a healthy copy; only
            // content findings abort the import. Unreadable surfaces as a
            // retryable error and the copy stays for the next attempt.
            if (integrityFindings.any { it.unreadable }) {
                throw TransientReadFailureException(
                    "integrity check could not read the copied files: " + integrityFindings.details())
            }
            throw IllegalArgumentException("integrity check failed: " + integrityFindings.details())
        }

        // Same-hash dedupe BEFORE creating a new record. The fresh copy is removed
        // unless it landed on the existing record's own directory (same-path
        // re-import: the files are identical, deleting them would destroy the record).
        // A dedupe-matched record whose directory is GONE is repointed at the fresh
        // copy instead (otherwise the re-import would "succeed" while leaving the
        // record pointing at nothing, and the fresh copy would be deleted).
        val sizeBytes = targetDir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
        // Road test 2026-10-08: EVERY import path (repo URL, folder, entry
        // JSON with no languages field) derives its languages from the
        // record's own display name when nothing declares them; one choke
        // point, on the same trimmed name the record carries (code review:
        // wiring only the repo branch left folder imports of the same model
        // forever blank).
        val effectiveLanguages =
            languages.ifEmpty { Language.deriveLanguageHintsFromName(displayName.trim()) }
        val existing = store.records().firstOrNull { it.files == pins }
        if (existing != null) {
            val existingDirValid = File(existing.dir).exists()
            if (existing.dir != targetDir.absolutePath && existingDirValid) {
                targetDir.deleteRecursively()
            }
            val updated = existing.copy(
                displayName = displayName.trim(),
                family = family,
                modelType = effectiveModelType,
                languages = effectiveLanguages,
                options = options,
                // TASK-968: the streaming flag rides the re-import (an
                // index entry re-importing the same files with streaming
                // flipped to true must upgrade the record, not keep the
                // stale offline import's flag).
                streaming = effectiveStreaming || existing.streaming,
                // Licence: a fresh declaration refreshes, an absent one
                // PRESERVES the existing value (the sourceUrl/linkedCatalog
                // carry-preservation rule: a plain re-import must not erase
                // what the original import recorded).
                licence = licence?.takeIf { it.isNotBlank() } ?: existing.licence,
                // Refresh the URL only when the re-import CARRIES one: a folder
                // re-import over a URL-imported record must not erase its
                // provenance while leaving source=URL (code review 2026-09-03;
                // the reverse direction is symmetric).
                sourceUrl = sourceUrl ?: existing.sourceUrl,
                dir = if (existingDirValid) existing.dir else targetDir.absolutePath,
                // TASK-801: backfill the catalog link only when absent (a
                // plain folder re-import of the same files must not erase one).
                linkedCatalog = existing.linkedCatalog ?: linkedCatalog,
            )
            store.update(updated)
            Log.i(TAG, "Re-import deduped onto existing record ${existing.backendId} (dirValid=$existingDirValid)")
            return updated
        }

        val record = ExternalModelRecord(
            id = uuid(),
            displayName = displayName.trim(),
            dir = targetDir.absolutePath,
            family = family,
            modelType = effectiveModelType,
            languages = effectiveLanguages,
            source = source,
            sourceUrl = sourceUrl,
            options = options,
            files = pins,
            sizeBytes = sizeBytes,
            importedAt = System.currentTimeMillis(),
            streaming = effectiveStreaming,
            linkedCatalog = linkedCatalog,
            licence = licence?.takeIf { it.isNotBlank() },
        )
        store.add(record)
        Log.i(TAG, "Imported external model ${record.backendId} from $displayName ($sizeBytes bytes)")
        return record
    }

    /** Unconditional disk pre-flight (spec binding): the import doubles disk usage. */
    private fun requireDiskSpace(root: File, totalBytes: Long) {
        // A non-existent directory reports usableSpace == 0 on Android: create the
        // root first so the pre-flight measures the real volume (device-test catch).
        root.mkdirs()
        if (totalBytes > root.usableSpace) {
            throw IllegalArgumentException(
                "not enough disk space: need ${totalBytes / (1024 * 1024)}MB, available ${root.usableSpace / (1024 * 1024)}MB")
        }
    }

    /** Id-fragment target dir under [root], clean-replaced on collision (TASK-313 lesson). */
    private fun freshTargetDir(root: File, displayName: String): File {
        root.mkdirs()
        val targetDir = File(root, sanitizeDirName(displayName) + "-" + uuid().take(6))
        if (targetDir.exists()) targetDir.deleteRecursively()
        targetDir.mkdirs()
        return targetDir
    }

    /**
     * Runs [block]; on failure removes [targetDir] so no half-imported dir
     * survives. TASK-482 review: a TRANSIENT read failure must not delete a
     * healthy multi-GB copy, so the unreadable signal (IllegalStateException
     * from the integrity gate) passes through WITHOUT the cleanup delete;
     * the copy stays for a clean retry.
     */
    private suspend fun <R> importCleaningUpOnFailure(targetDir: File, block: suspend () -> R): R =
        try {
            block()
        } catch (e: TransientReadFailureException) {
            throw e
        } catch (e: Exception) {
            targetDir.deleteRecursively()
            throw e
        }

    /** TASK-658: internal so ModelAccuracyTest can anchor the accuracy
     *  artifact's Python-side sanitize mirror against THIS rule (the drift
     *  tripwire the generator script alone cannot provide). */
    internal fun sanitizeDirName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]"), "-")
            .replace(Regex("-+"), "-")
            .trim('-', '.')
            .takeIf { it.isNotBlank() } ?: "model"
}

/** True for filename-safe bytes ([A-Za-z0-9._-]), the name characters a sidecar
 *  reference can be walked back over. */
private fun isFileNameByte(b: Byte): Boolean {
    val c = b.toInt() and 0xFF
    return c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c in '0'.code..'9'.code ||
        c == '.'.code || c == '_'.code || c == '-'.code
}

/**
 * Streaming scanner for split-ONNX external-data references: feed it the same
 * chunks another pass already streams (the import copy loop or the download
 * hash verification), and it collects the sidecar names (e.g.
 * "whisper_encoder.int8.onnx.data") the protobuf references, without a second
 * full read of the big file. One reused scratch buffer per file; the rolling
 * carry keeps chunk-straddling matches findable. Chunks must not exceed
 * [ExternalModelImporter.COPY_BUFFER].
 */
internal class SidecarReferenceScanner {
    private val window = ExternalModelImporter.SIDECAR_MAX_NAME + ".onnx.weights".length
    private val buf = ByteArray(window + ExternalModelImporter.COPY_BUFFER)
    private var carryLen = 0
    private val found = LinkedHashSet<String>()

    /** Feeds the next [len] bytes of [chunk]; scans carry+chunk in the reused buffer. */
    fun feed(chunk: ByteArray, len: Int) {
        if (len <= 0) return
        check(carryLen + len <= buf.size) { "sidecar scan chunk exceeds buffer" }
        System.arraycopy(chunk, 0, buf, carryLen, len)
        val total = carryLen + len
        for (marker in ExternalModelImporter.SIDECAR_MARKERS) {
            var from = 0
            while (true) {
                val at = SherpaBackend.indexOfSubsequence(buf, marker, from, total)
                if (at < 0) break
                var start = at
                while (start > 0 && isFileNameByte(buf[start - 1])) start--
                if (start < at) {
                    found.add(String(buf, start, at + marker.size - start, Charsets.US_ASCII))
                }
                from = at + 1
            }
        }
        val keep = minOf(total, window)
        System.arraycopy(buf, total - keep, buf, 0, keep)
        carryLen = keep
    }

    /** All referenced sidecar names seen so far, in first-seen order. */
    fun names(): Set<String> = found
}

/**
 * TASK-482 review: the TRANSIENT-read signal from the import-time integrity
 * gate. A dedicated type (not IllegalStateException, which any check() can
 * throw): only this passes through [importCleaningUpOnFailure] without the
 * delete, keeping the no-heal-on-IO-hiccup contract independent of who else
 * throws ISE inside the block.
 */
class TransientReadFailureException(message: String) : IllegalStateException(message)
