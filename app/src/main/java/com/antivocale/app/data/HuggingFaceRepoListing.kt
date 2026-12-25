package com.antivocale.app.data

import com.antivocale.app.data.catalog.CatalogPin
import com.antivocale.app.data.catalog.ModelCatalogJson
import com.antivocale.app.transcription.ModelFamilySupport
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * TASK-973: an HTTP-level failure of a source fetch, carrying the status
 * code so callers can separate TRANSIENT server states (429, 5xx: retrying
 * later can succeed) from DEAD ones (404/410: the source is gone). Extends
 * IllegalArgumentException so every pre-existing catch of the old string
 * form keeps its semantics.
 */
class HttpSourceException(val code: Int, url: String) :
    IllegalArgumentException("fetch failed: HTTP $code for $url")

/**
 * TASK-1181: the listing matched more than one sherpa-onnx subtree (the
 * Shruti-ONNX shape: one <language>/sherpa-onnx folder per language), so the
 * GH #186 subtree preference cannot pick for the importer and an arbitrary
 * pick would import the wrong language. [subtreeCount] feeds the localized
 * import error; the English [message] is the fallback the headless/logcat
 * surfaces render.
 */
class AmbiguousSherpaSubtreeException(val subtreeCount: Int) :
    IllegalArgumentException(
        "this repository contains $subtreeCount sherpa-onnx model folders; paste the URL of " +
            "the one to import (e.g. https://huggingface.co/<owner>/<repo>/tree/main/<language>/sherpa-onnx)")

/**
 * HuggingFace repository listing for URL imports (spec: external models platform v2a,
 * Task 8). Files backed by LFS expose a server-side sha256 oid (a real integrity pin);
 * plain files expose only a git sha1, so their pin is computed on first download
 * (trust-on-first-use, the source is the user-chosen repo) and marked unverified.
 */
class HuggingFaceRepoListing(
    private val client: OkHttpClient = OkHttpClient(),
    private val apiBase: String = "https://huggingface.co",
) {

    sealed class HfFile {
        abstract val name: String
        /** Full repo path (may differ from [name] for subdirectory files). */
        abstract val repoPath: String
        data class Lfs(override val name: String, override val repoPath: String, val sha256: String, val size: Long) : HfFile()
        data class Plain(override val name: String, override val repoPath: String, val size: Long) : HfFile()
    }

    /**
     * A parsed import target (TASK-1181): [repoId] is "owner/repo";
     * [subpath] is the pasted /tree/main/<subpath> segment run, or the tail
     * segments of the bare "owner/repo/sub/dir" form (the same grammar
     * [HfUrls] uses for catalog repo values), or null for a repo root.
     */
    data class RepoTarget(val repoId: String, val subpath: String?)

    /**
     * Lists the repo's main-branch files, recursing into subdirectories
     * (GH #186: repos like Fritter keep the sherpa build under
     * sherpa-onnx/int8/, invisible to a root-only listing). The names
     * returned are BARE filenames (the path's last segment, matching
     * what every downstream consumer expects: the copy-plan keyword
     * matcher, the sidecar scanner, and the download URL builder).
     *
     * TASK-1181: [subpath] (from a pasted /tree/main/<subpath> URL) restricts
     * the listing to that subtree via a client-side prefix filter: the
     * recursive listing is already one request returning the whole tree, so
     * the server-side path form saves nothing and would move the contract
     * into the request URL shape the mock seam pins.
     *
     * When a sherpa-onnx subtree exists alongside other exports (at ANY depth:
     * root-level per GH #186, or nested as <language>/sherpa-onnx per the
     * Shruti-ONNX monorepo), a bare-name collision resolves in favor of the
     * sherpa-onnx copy (the NeMo decoder_joint would otherwise win the
     * "decoder" and "joint" keyword races but is not two separate files).
     * MORE THAN ONE distinct subtree is not decidable: [AmbiguousSherpaSubtreeException]
     * asks for the language-folder URL instead of an arbitrary pick. Known
     * edge, accepted: this listing also serves the LiteRT-LM importer, so a
     * repo carrying both multiple sherpa subtrees and .litertlm files would
     * refuse the litertlm listing too; no such repo exists in practice and
     * the refusal is a typed, named error.
     */
    fun listFiles(repoId: String, subpath: String? = null): List<HfFile> {
        val request = okhttp3.Request.Builder()
            .url("$apiBase/api/models/$repoId/tree/main?recursive=true")
            .header("Accept", "application/json")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw HttpSourceException(response.code, repoId)
            }
            val body = response.body?.string() ?: throw IllegalArgumentException("empty listing body")
            val entries = JSONArray(body)
            val all = buildList {
                for (i in 0 until entries.length()) {
                    val e = entries.getJSONObject(i)
                    if (e.optString("type") != "file") continue
                    val path = e.optString("path")
                    val size = e.optLong("size", 0L)
                    val lfs = e.optJSONObject("lfs")
                    if (lfs != null) {
                        val oid = lfs.optString("oid")
                        if (oid.length == 64) {
                            add(HfFile.Lfs(path, path, oid, lfs.optLong("size", size)))
                            continue
                        }
                    }
                    add(HfFile.Plain(path, path, size))
                }
            }
            val scoped = if (subpath == null) {
                all
            } else {
                val prefix = "$subpath/"
                all.filter { it.repoPath.startsWith(prefix) }.also {
                    if (it.isEmpty()) throw IllegalArgumentException("no files under '$subpath' in $repoId")
                }
            }
            // Prefer the sherpa-onnx subtree when exactly one exists (any
            // depth; see KDoc), then flatten to bare filenames: every
            // downstream consumer (the copy plan, the sidecar scanner, the
            // URL builder) works on bare names. The full repo path rides in
            // [HfFile.repoPath].
            val bySubtree = LinkedHashMap<String, MutableList<HfFile>>()
            for (f in scoped) {
                sherpaSubtreeRoot(f.repoPath)?.let { root ->
                    bySubtree.getOrPut(root) { mutableListOf() }.add(f)
                }
            }
            val effective = when (bySubtree.size) {
                0 -> scoped
                1 -> bySubtree.values.first()
                else -> throw AmbiguousSherpaSubtreeException(bySubtree.size)
            }
            return effective.map { f ->
                val bare = f.name.substringAfterLast('/')
                when (f) {
                    is HfFile.Lfs -> HfFile.Lfs(bare, f.repoPath, f.sha256, f.size)
                    is HfFile.Plain -> HfFile.Plain(bare, f.repoPath, f.size)
                }
            }
        }
    }

    /** Direct download URL for one repo file on the main branch. */
    fun resolveUrl(repoId: String, fileName: String): String =
        "$apiBase/$repoId/resolve/main/$fileName"

    /** Small GET for entry JSON and other textual metadata. */
    fun fetchText(url: String): String {
        val request = okhttp3.Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw HttpSourceException(response.code, url)
            }
            return response.body?.string() ?: throw IllegalArgumentException("empty body for $url")
        }
    }

    companion object {
        /**
         * "https://huggingface.co/owner/repo(/tree/<rev>[/subpath])" or bare
         * "owner/repo(/subpath)" -> [RepoTarget]. Any revision parses (the
         * listing API and the resolve URLs always address main, exactly as
         * they did before subpaths existed); "blob" views parse like "tree".
         */
        fun parseRepoTarget(url: String): RepoTarget? {
            val trimmed = url.trim().removeSuffix("/")
            val startsHttp = trimmed.startsWith("http")
            val path = if (startsHttp) {
                runCatching { java.net.URI(trimmed).path }.getOrNull() ?: return null
            } else {
                // The http branch drops query/fragment via URI.path; the bare
                // form strips them by hand (review F2: "owner/repo?tab=readme"
                // must not bake the query into the repoId).
                trimmed.substringBefore('?').substringBefore('#')
            }
            val parts = path.trim('/').split('/').filter { it.isNotEmpty() }
            if (parts.size < 2) return null
            val (owner, repo) = parts[0] to parts[1]
            if (owner.isBlank() || repo.isBlank()) return null
            // "https://huggingface.co/<owner>/tree/..." (a user page, not a
            // repo): the marker lands in the repo slot; treat it as the
            // malformed paste it is instead of querying a repo named "tree".
            if (repo == "tree" || repo == "blob") return null
            if (startsHttp) {
                // Host equality, not substring: "https://evil.com/huggingface.co/x"
                // would pass a contains() check.
                val host = runCatching { java.net.URI(trimmed).host }.getOrNull() ?: return null
                if (host != "huggingface.co" && host != "www.huggingface.co") return null
            }
            val rest = parts.drop(2)
            val tail = when (rest.firstOrNull()) {
                "tree", "blob" -> rest.drop(2)
                else -> rest
            }
            val subpath = tail.joinToString("/").takeIf { it.isNotEmpty() }
                // URI.getPath already percent-decoded the http branch once
                // (double-decoding would corrupt folder names that contain a
                // literal %); only the bare hand-split form still carries
                // escapes (review F1).
                ?.let { if (startsHttp) it else decodeSubpath(it) }
            return RepoTarget("$owner/$repo", subpath)
        }

        /**
         * Segment-wise percent decode for the BARE "owner/repo/<subpath>"
         * form only (review F1): the tree API returns decoded paths, and a
         * hand-typed bare subpath may still carry escapes. Per-segment
         * decoding keeps an encoded %2F from merging segments; '+' stays a
         * literal plus because its space meaning is a QUERY convention, not
         * a path one (the standard %2B shield). A segment with a malformed
         * escape keeps its raw form rather than failing the whole paste.
         */
        private fun decodeSubpath(subpath: String): String =
            subpath.split('/').joinToString("/") { segment ->
                runCatching { java.net.URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8") }
                    .getOrDefault(segment)
            }

        /** "https://huggingface.co/owner/repo(/tree/main)" or bare "owner/repo" -> "owner/repo". */
        fun parseRepoId(url: String): String? = parseRepoTarget(url)?.repoId

        /**
         * The sherpa-onnx subtree a repo path belongs to, at any depth:
         * "sherpa-onnx/int8/e.onnx" -> "sherpa-onnx";
         * "as/sherpa-onnx/e.onnx" -> "as/sherpa-onnx"; null when the path is
         * not inside one (GH #186's root-level rule generalized, TASK-1181).
         */
        internal fun sherpaSubtreeRoot(path: String): String? = when {
            path.startsWith("sherpa-onnx/") -> "sherpa-onnx"
            else -> path.indexOf("/sherpa-onnx/")
                .takeIf { it >= 0 }
                ?.let { path.substring(0, it + "sherpa-onnx".length) }
        }
    }
}

/**
 * Single-model catalog-entry JSON (the same schema a catalog lists many of; a bare
 * entry URL is how third parties share one model with integrity). Every file MUST
 * carry a sha256; entries without one are rejected. "size" is optional and only
 * feeds the disk pre-flight.
 */
object ExternalModelEntryJson {

    /**
     * TASK-1226 slice 1: [pinHistory] carries the entry's superseded pins
     * (same wire shape as the built-in catalog file objects). The import
     * itself still downloads and verifies against the CURRENT
     * [sha256]/[size]; the record it writes pins the actual imported
     * bytes, so the load gate never consults the catalog. The field is
     * schema completeness for the slices that read it.
     */
    data class EntryFile(
        val name: String,
        val url: String,
        val sha256: String,
        val size: Long,
        val pinHistory: List<CatalogPin> = emptyList(),
    )

    /**
     * TASK-1007: a supplement rides OUTSIDE [Entry.files] (completeness is
     * files-only, so a dir without its supplements stays a valid install
     * forever). External entries carry an EXPLICIT url (they have no source
     * repo to derive one from, unlike built-in catalog variants). The
     * dictionary supplement pass fetches these into installed model dirs.
     */
    data class EntrySupplement(val name: String, val url: String, val sha256: String)

    data class Entry(
        val name: String,
        val family: ModelFamily,
        val modelType: String,
        val languages: List<String>,
        val options: Map<String, String>,
        val files: List<EntryFile>,
        /** TASK-368: streaming zipformer transducer (TRANSDUCER only). */
        val streaming: Boolean = false,
        /**
         * Optional licence string. Entry JSON may author one; the schema-1
         * manifest synthesis fills it from the manifest's "licence"/"terms".
         * Persisted onto the record; entry-JSON parse does not read it yet
         * (no shipped entry declares it).
         */
        val licence: String? = null,
        /** TASK-1007: optional biasing supplements; absent = none. */
        val supplements: List<EntrySupplement> = emptyList(),
    )

    fun parse(text: String): Entry {
        val o = JSONObject(text)
        val filesJson = o.getJSONArray("files")
        val files = buildList {
            for (i in 0 until filesJson.length()) {
                val f = filesJson.getJSONObject(i)
                val sha = f.optString("sha256", "")
                if (sha.length != 64) {
                    throw IllegalArgumentException(
                        "entry file ${f.optString("name")} is missing its sha256 pin; hashless entries are rejected")
                }
                if (!f.has("size") || f.isNull("size")) {
                    // The disk pre-flight is unconditional (spec binding): an entry
                    // without a declared size cannot be pre-flighted, so it is rejected.
                    throw IllegalArgumentException(
                        "entry file ${f.optString("name")} is missing its size; entries must declare it")
                }
                add(EntryFile(
                    f.getString("name"), f.getString("url"), sha, f.getLong("size"),
                    pinHistory = ModelCatalogJson.parsePinHistory(
                        f.optJSONArray("history"),
                        "entry '${o.optString("name")}'",
                        f.getString("name"),
                        sha,
                    ),
                ))
            }
        }
        if (files.isEmpty()) throw IllegalArgumentException("entry has no files")

        // Parse family with default to TRANSDUCER for legacy entries. A bare
        // valueOf would throw an enum-internal message, so wrap it with the same
        // named unknown-family error shape ExternalCatalog.parseIndex documents.
        val familyStr = o.optString("family", "TRANSDUCER")
        val family = try {
            ModelFamily.valueOf(familyStr)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("entry '${o.optString("name")}' has unknown family: $familyStr")
        }

        // Parse options (null-tolerant, absent → empty map)
        val options = o.optStringMap("options")

        // TASK-368: streaming flag, TRANSDUCER-only. The single choke point for
        // the restriction: entry JSON, and through it every import path.
        val streaming = o.optBoolean("streaming", false)
        if (streaming && family != ModelFamily.TRANSDUCER) {
            throw IllegalArgumentException(
                "entry '${o.optString("name")}': streaming=true is only supported for the TRANSDUCER family")
        }

        // Languages are a mandatory field of every explicit-family entry; only
        // legacy entries (no "family" key, parsed as TRANSDUCER above) may omit
        // them, so the rule reads as a languages requirement, not a family one.
        val languagesArray = o.optJSONArray("languages")
        val languages: List<String> = when {
            languagesArray != null -> languagesArray.optStringList()
            o.has("family") -> throw IllegalArgumentException(
                "entry '${o.optString("name")}' must declare languages")
            else -> emptyList() // legacy entry without family: languages optional
        }

        // modelType defaulting and family validation live in the shared table
        // ([ModelFamilySupport]), single definition with the importer entries.
        val modelType = if (o.has("modelType")) {
            o.getString("modelType")
        } else {
            ModelFamilySupport.defaultModelType(family)
                ?: throw IllegalArgumentException(ModelFamilySupport.CTC_MODEL_TYPE_REQUIRED)
        }
        if (!ModelFamilySupport.isValidModelType(family, modelType)) {
            throw IllegalArgumentException(
                "$family family has invalid modelType: $modelType (valid values depend on the family; " +
                    "CTC takes nemo_ctc, zipformer_ctc, omnilingual_ctc or paraformer, TRANSDUCER takes nemo_transducer, " +
                    "conformer_transducer, or empty, WHISPER/SENSE_VOICE/CANARY/MOONSHINE/DOLPHIN take empty)")
        }

        // TASK-1007: optional supplements. Unlike files (whose missing pin
        // rejects the whole entry, an integrity contract), a malformed
        // supplement is SKIPPED: it is auxiliary metadata, and blocking the
        // import of a loadable model over an optional file's typo inverts
        // the optionality contract (review F5). A size is not required
        // because supplements never feed the disk pre-flight.
        val supplementsJson = o.optJSONArray("supplements")
        val supplements = buildList {
            if (supplementsJson != null) {
                for (i in 0 until supplementsJson.length()) {
                    val s = supplementsJson.getJSONObject(i)
                    val sha = s.optString("sha256", "")
                    if (sha.length != 64 || !s.has("url")) continue
                    add(EntrySupplement(s.getString("name"), s.getString("url"), sha))
                }
            }
        }

        return Entry(
            name = o.getString("name"),
            family = family,
            modelType = modelType,
            languages = languages,
            options = options,
            files = files,
            streaming = streaming,
            supplements = supplements,
        )
    }
}
