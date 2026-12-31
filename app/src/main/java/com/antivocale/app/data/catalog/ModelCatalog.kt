package com.antivocale.app.data.catalog

import com.antivocale.app.util.LanguageNames
import com.antivocale.app.util.LanguageTags

import com.antivocale.app.data.HfUrls
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.transcription.ModelFamilySupport
import org.json.JSONArray
import org.json.JSONObject

/**
 * Unified catalog model + parser (spec: catalog-driven backend platform v3).
 *
 * ONE schema serves both sides of the platform:
 *  - the bundled built-in catalog (`assets/models_catalog.json`, a
 *    `{"schemaVersion", "models": [...]}` document; every built-in sherpa-onnx
 *    model is one entry), and
 *  - a single external entry (user JSON): the same object minus the
 *    built-in-only fields (`id`, `variants`, per-variant `source`, `storageDir`,
 *    `shareAlias`, ...).
 *
 * Display contract (user decision): built-in entries reference localized strings
 * by resource NAME ([CatalogDisplay.Resource]); external entries MUST carry
 * literal `name`/`description` strings ([CatalogDisplay.Literal]) that the UI
 * shows as-is regardless of the device language.
 *
 * The parser is strict: every structural error throws
 * [IllegalArgumentException] with the offending entry/file named, so a wrong
 * catalog fails at import/startup, never mid-flight.
 */
object ModelCatalogJson {

    const val SCHEMA_VERSION = 1

    /**
     * TASK-1226 slice 1: the per-file pin-history bound (AC #1). At most
     * this many superseded revisions ride a file object; scripts/
     * check-catalog-health.py mirrors the same bound offline.
     */
    internal const val MAX_PIN_HISTORY = 3

    /**
     * The runtime values a built-in entry may declare (message derives, no
     * drift). Internal-visible so the bundled-catalog pin test asserts the
     * SAME set instead of a drifting mirror.
     */
    internal val KNOWN_RUNTIMES = setOf("offline", "online", "litertlm")

    /**
     * The wire keys a pin-history row may carry: the history-row analogue
     * of [CONSUMED_FLAG_KEYS] (a dead key must fail at the parse boundary
     * instead of re-entering the schema silently - PR #28's rule).
     */
    private val KNOWN_PIN_HISTORY_KEYS = setOf("name", "sha256", "size")

    /**
     * Flag keys the engine actually consumes, by field of [CatalogFlags]. A key not
     * in this set is a dead flag — parse-time rejection (rather than silent dropping)
     * keeps dead flags from re-entering the catalog unnoticed. "The engine"
     * is the BUILT-IN SherpaBackend: external-entry JSONs may declare these
     * keys and the external backend ignores the qwen3-specific ones (an
     * accepted no-op class; TASK-795 review F5). One display-fact exception
     * rides the same set: forcesVadAlignedChunking is a catalog display
     * input the engine never reads (TASK-364 lineage; the runtime policy
     * stays the authority).
     */
    private val CONSUMED_FLAG_KEYS = setOf(
        "defaultVariant",
        "ensureParentDirs",
        "tailPadSeconds",
        "languageOption",
        "passLanguage",
        "metaKeys",
        "skipMetadataCheck",
        "whisperTailPaddings",
        "blankPenalty",
        "maxNewTokens",
        "maxTotalLen",
        "chunkDurationSeconds",
        "maxAudioDurationSeconds",
        "forcesVadAlignedChunking",
    )

    /**
     * Parses the bundled catalog document (array of entries). Entries are the
     * full built-in shape ([CatalogEntry.id] and [CatalogEntry.variants] are
     * required).
     */
    fun parseCatalog(text: String): List<CatalogEntry> {
        val o = JSONObject(text)
        val version = o.optInt("schemaVersion", SCHEMA_VERSION)
        require(version == SCHEMA_VERSION) {
            "unsupported catalog schemaVersion $version (expected $SCHEMA_VERSION)"
        }
        val models = o.getJSONArray("models")
        return buildList {
            for (i in 0 until models.length()) {
                add(parseEntry(models.getJSONObject(i)))
            }
        }
    }

    /**
     * Parses a single entry object as text: either a built-in entry or an
     * external single-entry JSON (name/description literal, files with
     * url+sha256+size). External entries are rejected unless every file carries
     * its integrity pin and size (the import pre-flight is unconditional).
     */
    fun parseEntry(text: String): CatalogEntry = parseEntry(JSONObject(text))

    private fun parseEntry(o: JSONObject): CatalogEntry {
        val isExternal = !o.has("id")
        if (isExternal) return parseExternalEntry(o)

        val id = o.getString("id")
        val runtime = o.getString("runtime")
        require(runtime in KNOWN_RUNTIMES) {
            "entry $id: unsupported runtime '$runtime' (expected ${KNOWN_RUNTIMES.joinToString()})"
        }
        val variantArr = o.getJSONArray("variants")
        require(variantArr.length() > 0) { "entry $id has no variants" }
        val variants = buildList {
            for (i in 0 until variantArr.length()) add(parseVariant(variantArr.getJSONObject(i), id))
        }
        val flags = parseFlags(o.optJSONObject("flags"))
        // TASK-795 review F1: a qwen3_asr entry with an undeclared decode
        // budget parses clean here and hard-aborts NATIVELY at model load
        // (sherpa's Validate exits the process); the parser's own contract
        // is a named, fail-fast error instead.
        if (o.getString("modelType") == "qwen3_asr") {
            require(flags.maxTotalLen > 0 && flags.maxNewTokens > 0) {
                "entry $id: qwen3_asr must declare maxTotalLen and maxNewTokens > 0 " +
                    "(sherpa rejects non-positive values with a native process exit)"
            }
        }
        return CatalogEntry(
            id = id,
            runtime = runtime,
            modelType = o.getString("modelType"),
            family = o.getString("family"),
            display = requireNotNull(
                o.opt("display")?.let(::parseDisplay) ?: variants.first().title
            ) { "entry $id must declare display (or variant titles)" },
            hasExplicitDisplay = o.has("display"),
            description = o.opt("description")?.let(::parseDisplay),
            noteKey = o.optString("noteKey", "").ifBlank { null },
            speedComparison = o.optBoolean("speedComparison", false),
            shareAlias = o.optString("shareAlias", ""),
            storageDir = o.optString("storageDir", "").ifBlank { null },
            flags = flags,
            languages = optStringList(o, "languages"),
            variants = variants,
        )
    }

    /** External single entry: literal display, one synthesized variant carrying the files. */
    private fun parseExternalEntry(o: JSONObject): CatalogEntry {
        val display = parseDisplay(o.opt("name") ?: o.opt("display")
            ?: throw IllegalArgumentException("external entry must declare a literal name"))
        require(display is CatalogDisplay.Literal) {
            "external entry name must be a literal string (external strings are never localized)"
        }
        val description = o.opt("description")?.let(::parseDisplay)
        val filesArr = o.optJSONArray("files")
            ?: throw IllegalArgumentException("external entry '${display.text}' has no files")
        require(filesArr.length() > 0) { "external entry '${display.text}' has no files" }
        val files = buildList {
            for (i in 0 until filesArr.length()) {
                add(parseExternalFile(filesArr.getJSONObject(i), display.text))
            }
        }
        return CatalogEntry(
            id = "",
            runtime = "offline",
            // Absent-key default from the shared table (single definition
            // with the importer); keyed on the parser's TRANSDUCER family
            // default because family is an unvalidated string at this layer
            // (the production import funnel is family-aware and validates;
            // this parser's absent-key shape is transducer-valid only). The
            // elvis keeps the documented fail-fast contract if the table
            // ever drops the transducer default.
            modelType = o.optString(
                "modelType",
                ModelFamilySupport.defaultModelType(ModelFamily.TRANSDUCER)
                    ?: throw IllegalArgumentException(
                        "external entry without modelType and no shared default for the transducer family")),
            family = o.optString("family", "TRANSDUCER"),
            display = display,
            hasExplicitDisplay = o.has("display") || o.has("name"),
            description = description,
            flags = parseFlags(o.optJSONObject("flags")),
            languages = optStringList(o, "languages"),
            variants = listOf(
                CatalogVariant(
                    name = "default",
                    title = display,
                    description = description,
                    dirName = "",
                    estimatedSizeMB = 0,
                    languages = optStringList(o, "languages"),
                    source = CatalogSource(kind = "url"),
                    files = files,
                )
            ),
        )
    }

    private fun parseVariant(o: JSONObject, entryId: String): CatalogVariant {
        val name = o.getString("name")
        val filesArr = o.optJSONArray("files")
            ?: throw IllegalArgumentException("entry $entryId variant $name has no files")
        require(filesArr.length() > 0) { "entry $entryId variant $name has no files" }
        val files = parseFileArray(filesArr, entryId, name, allowRepo = false)
        val supplementsArr = o.optJSONArray("supplements")
        val supplements =
            if (supplementsArr == null) emptyList()
            else parseFileArray(supplementsArr, entryId, name, allowRepo = true)
        return CatalogVariant(
            name = name,
            title = o.opt("title")?.let(::parseDisplay),
            description = o.opt("description")?.let(::parseDisplay),
            badgeKey = o.optString("badgeKey", "").ifBlank { null },
            dirName = o.getString("dirName"),
            estimatedSizeMB = o.getLong("estimatedSizeMB"),
            languages = optStringList(o, "languages"),
            source = parseSource(o.getJSONObject("source"), entryId, name),
            files = files,
            supplements = supplements,
            requiresAuth = o.optBoolean("requiresAuth", false),
            deprecated = o.optBoolean("deprecated", false),
        )
    }

    /** One files/supplements JSON array -> [CatalogFile] list. */
    private fun parseFileArray(
        arr: JSONArray,
        entryId: String,
        variantName: String,
        allowRepo: Boolean,
    ): List<CatalogFile> = buildList {
        for (i in 0 until arr.length()) {
            add(parseBuiltInFile(arr.get(i), entryId, variantName, allowRepo))
        }
    }

    /**
     * Built-in files: plain name shorthand or an object that may pin sha256.
     * The per-file repo override is SUPPLEMENT-only ([allowRepo]): the
     * downloader routes every required file through the variant's source
     * repo, so a repo key on a files[] entry would promise routing the
     * machinery does not deliver (wrong-repo fetch, pin mismatch, heal
     * loop) - reject it at the parse boundary instead.
     */
    private fun parseBuiltInFile(
        raw: Any,
        entryId: String,
        variantName: String,
        allowRepo: Boolean,
    ): CatalogFile = when (raw) {
        is String -> CatalogFile(name = raw)
        is JSONObject -> {
            val repo = raw.optString("repo", "").ifBlank { null }
            require(allowRepo || repo == null) {
                "entry $entryId variant $variantName: per-file repo is supplements-only"
            }
            val name = raw.getString("name")
            val sha = raw.optString("sha256", "").ifBlank { null }
            CatalogFile(
                name = name,
                sha256 = sha,
                repo = repo,
                gunzip = raw.optJSONObject("gunzip")?.let {
                    parseGunzip(it, "entry $entryId variant $variantName", name)
                },
                pinHistory = parsePinHistory(
                    raw.optJSONArray("history"),
                    "entry $entryId variant $variantName",
                    name,
                    sha,
                ),
            )
        }
        else -> throw IllegalArgumentException(
            "entry $entryId variant $variantName: files must be strings or objects")
    }

    /** TASK-1409: the wire keys a gunzip target may carry (PR #28's rule). */
    private val KNOWN_GUNZIP_KEYS = setOf("name", "sha256", "size")

    /**
     * TASK-1409: a gz file's uncompressed target, {name, sha256, size},
     * strict (unknown keys rejected like dead flags). The size feeds the
     * installer's space check; the sha256 is the gate a damaged-but-
     * loadable pack cannot pass (the 1408 spike: one damaged pack decoded
     * a third of the text with no error).
     */
    private fun parseGunzip(o: JSONObject, scope: String, fileName: String): CatalogGunzipTarget {
        val unknown = o.keys().asSequence().filterNot { it in KNOWN_GUNZIP_KEYS }.toList()
        require(unknown.isEmpty()) {
            "$scope file $fileName: gunzip target carries unknown key(s): ${unknown.joinToString()}"
        }
        val name = o.getString("name")
        val sha = o.getString("sha256")
        require(sha.length == 64 && sha.all { it in "0123456789abcdefABCDEF" }) {
            "$scope file $fileName: gunzip sha256 is not 64-hex"
        }
        require(name != fileName) {
            "$scope file $fileName: gunzip target name must differ from the gz name"
        }
        require(!o.isNull("size") && o.getLong("size") > 0) {
            "$scope file $fileName: gunzip target needs a positive size (the installer's space check)"
        }
        return CatalogGunzipTarget(name = name, sha256 = sha, sizeBytes = o.getLong("size"))
    }

    /** External files: url + sha256 (64 hex) + size are all mandatory. */
    private fun parseExternalFile(o: JSONObject, entryName: String): CatalogFile {
        val name = o.getString("name")
        val sha = o.optString("sha256", "")
        require(sha.length == 64) {
            "external entry '$entryName' file $name is missing its sha256 pin; hashless entries are rejected"
        }
        if (!o.has("size") || o.isNull("size")) {
            throw IllegalArgumentException(
                "external entry '$entryName' file $name is missing its size; entries must declare it")
        }
        val url = o.optString("url", "")
        require(url.isNotBlank()) { "external entry '$entryName' file $name is missing its url" }
        return CatalogFile(
            name = name,
            url = url,
            sha256 = sha,
            size = o.getLong("size"),
            pinHistory = parsePinHistory(
                o.optJSONArray("history"),
                "external entry '$entryName'",
                name,
                sha,
            ),
        )
    }

    /**
     * TASK-1226 slice 1: a file's superseded-pin history, wire rows
     * {name, sha256, size?}, newest-superseded first, at most
     * [MAX_PIN_HISTORY] rows. The current pin stays the file's own
     * sha256/size fields, so a JSON without a history is a history of one
     * (backward-compatible default) and every existing consumer of the
     * current pin parses unchanged. Strict like the rest of the parser:
     * a row naming another file, a non-64-hex sha, a sha duplicating the
     * current pin or an earlier row, more rows than the bound, or a
     * non-positive size fail at the parse boundary with the file named.
     * The row's size is OPTIONAL: a superseded revision's byte count is
     * not always recoverable (upstream re-exports replace bytes), and a
     * mandatory size would invite fabricated numbers. Unknown row keys
     * are rejected like dead flags ([KNOWN_PIN_HISTORY_KEYS], PR #28's
     * rule). [scope] is the entry/variant prefix of the error message;
     * the file name is appended here (one fact, one parameter).
     */
    internal fun parsePinHistory(
        arr: JSONArray?,
        scope: String,
        fileName: String,
        currentSha: String?,
    ): List<CatalogPin> {
        if (arr == null) return emptyList()
        val where = "$scope file $fileName"
        require(arr.length() <= MAX_PIN_HISTORY) {
            "$where: pin history exceeds the $MAX_PIN_HISTORY-revision bound"
        }
        val seen = mutableSetOf<String>()
        if (currentSha != null) seen.add(currentSha.lowercase())
        return buildList {
            for (i in 0 until arr.length()) {
                val row = arr.getJSONObject(i)
                val unknown = row.keys().asSequence().filterNot { it in KNOWN_PIN_HISTORY_KEYS }.toList()
                require(unknown.isEmpty()) {
                    "$where: history row carries unknown key(s): ${unknown.joinToString()}"
                }
                require(row.has("name") && row.has("sha256")) {
                    "$where: history row must carry name and sha256"
                }
                val name = row.getString("name")
                require(name == fileName) { "$where: history row names another file '$name'" }
                val sha = row.getString("sha256")
                require(sha.length == 64 && sha.all { it in "0123456789abcdefABCDEF" }) {
                    "$where: history sha256 is not 64-hex"
                }
                require(seen.add(sha.lowercase())) {
                    "$where: history sha256 duplicates the current pin or an earlier row"
                }
                val size = if (row.has("size") && !row.isNull("size")) row.getLong("size") else null
                require(size == null || size > 0) { "$where: history size must be positive" }
                add(CatalogPin(name, sha, size))
            }
        }
    }

    private fun parseSource(o: JSONObject, entryId: String, variantName: String): CatalogSource {
        val kind = o.getString("kind")
        return when (kind) {
            "huggingface" -> CatalogSource(
                kind = kind,
                repo = o.optString("repo", "").ifBlank {
                    throw IllegalArgumentException("entry $entryId variant $variantName: huggingface source needs a repo")
                },
            )
            "url" -> CatalogSource(
                kind = kind,
                template = o.optString("template", "").ifBlank {
                    throw IllegalArgumentException("entry $entryId variant $variantName: url source needs a template")
                }.let { t ->
                    require(t.contains("{file}")) {
                        "entry $entryId variant $variantName: url template must contain {file}"
                    }
                    t
                },
            )
            else -> throw IllegalArgumentException(
                "entry $entryId variant $variantName: unknown source kind '$kind' (expected 'huggingface' or 'url')")
        }
    }

    private fun parseFlags(o: JSONObject?): CatalogFlags {
        if (o == null) return CatalogFlags()
        // Fail-fast on any flag the engine does not consume: a dead flag must never
        // re-enter the catalog silently (it would be parsed, stored, and ignored).
        val unknown = o.keys().asSequence().filterNot { it in CONSUMED_FLAG_KEYS }.toList()
        require(unknown.isEmpty()) {
            "catalog flags must only contain engine-consumed keys, found: ${unknown.joinToString()}"
        }
        return CatalogFlags(
            defaultVariant = o.optString("defaultVariant", "").ifBlank { null },
            ensureParentDirs = o.optBoolean("ensureParentDirs", false),
            tailPadSeconds = o.optDouble("tailPadSeconds", 0.0),
            languageOption = o.optBoolean("languageOption", false),
            passLanguage = o.optBoolean("passLanguage", false),
            // TASK-412: null = not declared (falls back to the modelType
            // default); an EXPLICIT empty array = require nothing (the GH #68
            // channel the hotfix could not express).
            metaKeys = o.optJSONArray("metaKeys")?.let { arr ->
                buildList { for (i in 0 until arr.length()) add(arr.getString(i)) }
            },
            skipMetadataCheck = o.optBoolean("skipMetadataCheck", false),
            whisperTailPaddings = o.optInt("whisperTailPaddings", 0),
            blankPenalty = o.optDouble("blankPenalty", 0.0),
            maxNewTokens = o.optInt("maxNewTokens", 0),
            maxTotalLen = o.optInt("maxTotalLen", 0),
            chunkDurationSeconds = o.optInt("chunkDurationSeconds", 0),
            maxAudioDurationSeconds = o.optInt("maxAudioDurationSeconds", 0),
            forcesVadAlignedChunking = o.optBoolean("forcesVadAlignedChunking", false),
        )
    }

    private fun parseDisplay(raw: Any?): CatalogDisplay? = when (raw) {
        is String -> CatalogDisplay.Literal(raw)
        is JSONObject -> {
            val key = raw.optString("resourceKey", "")
            if (key.isNotBlank()) CatalogDisplay.Resource(
                key,
                // The wire format stays the JSON booleans; the ONE slot list
                // is derived here, the argument order being the canonical
                // (format) order.
                listOfNotNull(
                    PlaceholderSlot.SIZE.takeIf { raw.optBoolean("sizePlaceholder", false) },
                    PlaceholderSlot.COUNT.takeIf { raw.optBoolean("countPlaceholder", false) },
                    PlaceholderSlot.LANGS.takeIf { raw.optBoolean("langsPlaceholder", false) },
                ),
            )
            else CatalogDisplay.Literal(raw.optString("text", ""))
        }
        null -> null
        else -> throw IllegalArgumentException("display must be a string or an object")
    }

    private fun optStringList(o: JSONObject, key: String): List<String> {
        val arr = o.optJSONArray(key) ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) add(arr.getString(i))
        }
    }
}

/**
 * One format slot a catalog display may declare. TASK-946: the ONE
 * placeholder representation (the parallel countPlaceholder/sizePlaceholder
 * boolean paths are gone). Ordinal order IS the format-argument order: a
 * display's [CatalogDisplay.Resource.placeholders] lists slots lowest-ordinal
 * first, so the slot at position i formats the string's i+1-th positional
 * specifier (size=%1$d, count=%2$d). [ModelCatalogJson] builds the list in
 * this order and [CatalogDisplay.Resource] rejects any other order, so an
 * args/placeholder mismatch is unrepresentable in code.
 */
enum class PlaceholderSlot { SIZE, COUNT, LANGS }

/**
 * The ONE slot-to-value mapping: the args come back in slot order, reading
 * whatever size and count the caller's scope owns (the catalog entry/variant
 * via CatalogVariantUi; the model-info overlay's own variant, TASK-947).
 * The LANGS slot (TASK-1409 B1) formats the languages argument: deduped
 * BASE-language endonyms in declaration order (LanguageNames' native-name
 * policy, locale-independent, so the mapping stays pure), joined with a
 * comma. A pack whose codes are script variants of one language (ar, zh,
 * ja) names the language once, not twelve times.
 */
internal fun List<PlaceholderSlot>.formatArgs(
    sizeMB: Long,
    count: Int,
    /** The LANGS slot's PREBUILT value (one [formatLanguageListArg] per
     *  immutable code set; the callers cache it). */
    langsArg: String,
): List<Any> =
    map { slot ->
        when (slot) {
            PlaceholderSlot.SIZE -> sizeMB
            PlaceholderSlot.COUNT -> count
            PlaceholderSlot.LANGS -> langsArg
        }
    }

/** The LANGS slot's value: deduped base-language endonyms, ", "-joined. */
internal fun List<String>.formatLanguageListArg(): String =
    map { LanguageTags.primarySubtag(it) }
        .distinct()
        .joinToString(", ") { LanguageNames.nativeLanguageName(it) }

/**
 * One way to surface a display string. Built-in entries use [CatalogDisplay.Resource]
 * (a localized R.string by NAME); external entries always use [CatalogDisplay.Literal]
 * (the exact text from the user's JSON, shown regardless of locale).
 */
sealed interface CatalogDisplay {
    data class Resource(
        val key: String,
        /** The format slots this display consumes, in ordinal (format) order. */
        val placeholders: List<PlaceholderSlot> = emptyList(),
    ) : CatalogDisplay {
        init {
            require(placeholders == placeholders.distinct().sorted()) {
                "display $key: placeholder slots must be unique and in ordinal (format) order: $placeholders"
            }
        }
    }
    data class Literal(val text: String) : CatalogDisplay
}

/** Where a variant's files come from; [resolveUrl] derives per-file download urls. */
data class CatalogSource(
    /** "huggingface" (repo grammar resolved by [resolveUrl] via [HfUrls]) or "url" (template with {file}). */
    val kind: String,
    val repo: String? = null,
    val template: String? = null,
) {
    /**
     * TASK-1409: the ONE predicate for the url-template kind (a
     * pinned-revision source), so new comparison sites stop spelling the
     * raw string.
     */
    val isUrlTemplate: Boolean get() = kind == "url"

    init {
        require(kind == "huggingface" || kind == "url") { "unknown source kind: $kind" }
        if (kind == "huggingface") {
            require(!repo.isNullOrBlank()) { "huggingface source needs a repo" }
        }
    }

    fun resolveUrl(file: String): String = when (kind) {
        "huggingface" -> HfUrls.fileUrl(requireNotNull(repo), file)
        "url" -> {
            val t = requireNotNull(template) { "url source needs a template" }
            require(t.contains("{file}")) { "url template must contain {file}" }
            t.replace("{file}", file)
        }
        else -> throw IllegalArgumentException("unknown source kind: $kind")
    }
}

/**
 * One superseded revision of a catalog file's shipped bytes (TASK-1226
 * slice 1). The current revision stays [CatalogFile.sha256]/[CatalogFile.size];
 * these rows are the pin history a load gate accepts alongside it, so an
 * install made on an older shipped pin keeps loading when the catalog
 * re-pins. [size] is null when that revision's byte count was not recorded
 * (only its hash shipped).
 */
data class CatalogPin(
    val name: String,
    val sha256: String,
    val size: Long? = null,
)

/**
 * TASK-1409: the uncompressed artifact a downloaded .gz must become
 * before the model is usable (TinyASR ships .tzf.gz/.onnx.gz/.bin.gz;
 * the engine loads the uncompressed files). [sha256] and [sizeBytes]
 * pin the UNCOMPRESSED bytes: the installer's space check uses the
 * size, and the sha is the only gate a gz that decompresses into
 * damaged-but-loadable bytes cannot pass.
 */
data class CatalogGunzipTarget(
    val name: String,
    val sha256: String,
    val sizeBytes: Long,
)

/** One file of a variant: destination name (may include a subdir), optional pin/size. */
data class CatalogFile(
    val name: String,
    val url: String? = null,
    val sha256: String? = null,
    val size: Long? = null,
    /** Supplement-only: HuggingFace repo override when the supplement lives
     *  in a different repo than the variant's source (the streaming
     *  Nemotron's bpe.vocab sits on our mirror while the model stays on
     *  csukuangfj2's repo). */
    val repo: String? = null,
    /** TASK-1409: the uncompressed target this gz installs (see
     * [CatalogGunzipTarget]); null on plain files. */
    val gunzip: CatalogGunzipTarget? = null,
    /**
     * TASK-1226 slice 1: superseded revisions of this file's bytes, newest
     * first, at most [ModelCatalogJson.MAX_PIN_HISTORY]. Downloads and
     * completion checks validate against the CURRENT pin only; load gates
     * and the bundle-restore identity accept [acceptableShas].
     */
    val pinHistory: List<CatalogPin> = emptyList(),
) {
    /**
     * The shas a gate accepts for this file's bytes, newest revision first:
     * [currentSha] (the file's own pin, or a gate-supplied replacement such
     * as a healed pin), then the shipped history. Empty = unpinned (no
     * content check); a file with history but no current pin stays
     * content-checked against its shipped history. The ONE home of the
     * newest-first acceptance rule: the load gates and the bundle-restore
     * identity both derive through it, so the ordering cannot drift
     * between them.
     */
    fun acceptableShas(currentSha: String? = sha256): List<String> =
        listOfNotNull(currentSha) + pinHistory.map { it.sha256 }
}

/** One downloadable variant of an entry (e.g. Parakeet SmoothQuant vs Stock int8). */
data class CatalogVariant(
    val name: String,
    val title: CatalogDisplay? = null,
    val description: CatalogDisplay? = null,
    /** Optional R.string resource key for a badge rendered next to the card title. */
    val badgeKey: String? = null,
    val dirName: String,
    val estimatedSizeMB: Long,
    val languages: List<String> = emptyList(),
    val source: CatalogSource,
    val files: List<CatalogFile>,
    /**
     * TASK-994.1: supplementary pinned files fetched into the model dir
     * OUTSIDE the completeness contract ([files] alone decides validity, so
     * a dir without its supplements stays loadable forever and pre-supplement
     * installs never trip a heal). The startup supplement pass fetches the
     * missing ones for installed variants, gated on the personal dictionary
     * being non-empty; this is what delivers the transducer biasing vocab
     * (bpe.vocab) to existing installs without any full-model re-download.
     */
    val supplements: List<CatalogFile> = emptyList(),
    /**
     * The repo is HuggingFace-gated: the download needs the user's token
     * (HuggingFaceTokenManager) and the UI shows the add-token warning.
     * The catalog states it per variant, so no public-access probe is
     * needed (the pre-catalog Gemma downloader probed because it had no
     * per-variant knowledge).
     */
    val requiresAuth: Boolean = false,
    /**
     * TASK-1222: the variant is retired from the offering. Existing
     * installs keep loading (files, saved path and the pin gate are
     * untouched); new downloads are refused at ModelViewModel.startDownload
     * and the Models tab hides the variant from anyone without a copy on
     * disk. The next minor release removes the variant outright (the
     * removal task must keep the dirNames in the orphan cleaner's valid
     * set or installed dirs get reclaimed at upgrade).
     */
    val deprecated: Boolean = false,
)

/** Reusable, per-entry tuning flags — the formalized per-model workarounds. */
data class CatalogFlags(
    /** Variant auto-selected by default (entry with several variants). */
    val defaultVariant: String? = null,
    /** Create parent dirs for each file (tokenizer/ subdirectory, e.g. Qwen3-ASR). */
    val ensureParentDirs: Boolean = false,
    /**
     * Append this many seconds of silence before decode (transducer tail-token fix:
     * Parakeet/GigaAM offline 1s, Nemotron online 1.5s so the streaming encoder has a
     * complete final chunk).
     */
    val tailPadSeconds: Double = 0.0,
    /** Expose the per-stream language option (Nemotron online, "auto" or a code). */
    val languageOption: Boolean = false,
    /**
     * Pass the user's transcription-language code to the recognizer. Offline
     * models that understand a per-utterance language (Whisper): "auto" maps to
     * "" (let the model detect); a concrete code is passed through.
     */
    val passLanguage: Boolean = false,
    /** ONNX metadata keys required on the encoder; default = vocab_size (+ nemo keys for nemo_transducer). */
    val metaKeys: List<String>? = null,
    /** Skip the pre-native ONNX metadata scan (Whisper models carry no vocab_size metadata). */
    val skipMetadataCheck: Boolean = false,
    /** Whisper's native tailPaddings decode param, in 10ms units (e.g. 1000 = 10s). */
    val whisperTailPaddings: Int = 0,
    /** blankPenalty for the offline recognizer (Qwen3-ASR 1.0; 0.0 = sherpa default/disabled). */
    val blankPenalty: Double = 0.0,
    /** maxNewTokens for the offline recognizer (Qwen3-ASR 2048; sherpa
     *  rejects 0 natively, so a qwen3_asr entry must declare it). */
    val maxNewTokens: Int = 0,
    /**
     * maxTotalLen for the Qwen3-ASR decoder: the shared prompt+audio+output
     * budget. Two effects when it is too small (measured, TASK-795): audio
     * placeholders are dropped beyond ~38s of audio (13 tokens/s; a 30s
     * chunk is ~390 audio tokens + ~15 prompt), and generation stops early
     * mid-word once the budget fills, with NO log (the silent one).
     * 1024 covers a 30s chunk plus the 2048-token generation budget with
     * 2x headroom. sherpa rejects values <= 0 and the backend always
     * passes this field, so every qwen3_asr entry must declare it. The KV
     * cache transient scales with it on dynamic-dim exports (the official
     * 0.6B: ~110 MiB per 512 positions, float32, 28 layers): that is why
     * 1024 over 2048. Static-KV-dim exports ignore the flag entirely.
     */
    val maxTotalLen: Int = 0,
    /**
     * Max chunk duration in seconds for the orchestrator: >0 chunks longer audio
     * (Whisper/Qwen3-ASR/GigaAM 30, Parakeet 60); 0 processes the whole clip
     * in one pass (Nemotron streams).
     */
    val chunkDurationSeconds: Int = 0,
    /**
     * The model's own per-pass audio cap in seconds, as shown in the model list
     * (GH #49 display fact; Whisper/Qwen3-ASR 30); 0 = no known limit. Display
     * only: runtime duration ceilings come from AudioDurationPolicy, not this.
     */
    val maxAudioDurationSeconds: Int = 0,
    /**
     * TASK-1059 (GH #190) display fact: the backend FORCES VAD-aligned
     * segmentation for every variant of this entry (the llm backend's Gemma
     * rule; [TranscriptionBackend.requiresVadAlignedChunking] is the runtime
     * source). The forced alignment routes every run through the whole-file
     * PCM decode ([AudioDurationPolicy.decodePathFor] with vadEnabled=true),
     * so the streaming valve and its hours are unreachable and the honest
     * label is the device-memory-capped form, not ChunkedAnyLength. Mirror of
     * the backend fact, kept coherent for the declared variants by
     * ModelAudioLimitCatalogTest.
     */
    val forcesVadAlignedChunking: Boolean = false,
)

/** One model in the catalog: the identity + tuning + the variants to download. */
data class CatalogEntry(
    /** Backend id: a built-in BACKEND_ID constant ("sherpa-onnx", ...) or "" for an external single entry. */
    val id: String,
    /**
     * Recognizer family: "offline" (OfflineRecognizer), "online"
     * (OnlineRecognizer, streaming), or "litertlm" (the LiteRT-LM lane,
     * non-sherpa; never streaming).
     */
    val runtime: String,
    /** sherpa-onnx modelType: "nemo_transducer", "whisper", "qwen3_asr", "" (Nemotron online). */
    val modelType: String,
    /** Model family: "TRANSDUCER", "ENCODER_DECODER", "ENCODER_ONLY_CTC". */
    val family: String,
    val display: CatalogDisplay,
    /**
     * Whether the entry declares its own `display` (a fixed, localized name) vs
     * falling back to the first variant title. The registry uses this to decide
     * between a fixed display-name resource and path-derived names.
     */
    val hasExplicitDisplay: Boolean = false,
    val description: CatalogDisplay? = null,
    /** Info note resource key (ModelInfoProvider bestFor/notes). */
    val noteKey: String? = null,
    /** Whether the section header shows the model speed-comparison dialog. */
    val speedComparison: Boolean = false,
    /** Share-target activity-alias (built-ins only). */
    val shareAlias: String = "",
    /** filesDir subdir for built-ins; null for external entries (they own their dir). */
    val storageDir: String? = null,
    val flags: CatalogFlags = CatalogFlags(),
    /** Entry-level language support (variants may override). */
    val languages: List<String> = emptyList(),
    val variants: List<CatalogVariant>,
) {
    val isStreaming: Boolean get() = runtime == "online"

    fun variant(name: String?): CatalogVariant? = variants.firstOrNull { it.name == name }

    /** The strict dirName match the two recognizers below share. */
    private fun variantByDirName(dirName: String): CatalogVariant? =
        variants.firstOrNull { it.dirName == dirName }

    /**
     * The variant whose dirName matches the installed model directory, else the
     * default: the ONE "which variant is on disk" resolution, shared by the
     * sherpa engine init and the Settings language-picker derivation
     * (per-variant data like the language list must follow the installed
     * variant, never the default).
     */
    fun variantForDirName(dirName: String): CatalogVariant =
        variantByDirName(dirName) ?: defaultVariant

    /**
     * TASK-785: the variant resolved from a SAVED model path (its last
     * segment is the model dir, named after the variant), falling back to
     * the default when the path is null or names no declared variant. The
     * saved-path couplet the language policy and the Open Transcribe
     * capabilities derivation share.
     */
    fun variantForSavedPath(modelPath: String?): CatalogVariant =
        modelPath?.let { variantForDirName(java.io.File(it).name) } ?: defaultVariant

    /**
     * TASK-1384: the strict twin of [variantForSavedPath]: the variant whose
     * dirName matches the saved path's last segment, or null when the path is
     * null/blank or names NO declared variant (the blank-path null is part of
     * the twin's contract: drift consumers guard with isNullOrBlank anyway,
     * and a blank path names no variant). An unrecognized directory name
     * (a retired dirName of any variant) is unclaimable evidence, so drift
     * consumers must stay silent on it instead of guessing the default: the
     * strict dirName match the registry's display derivation and
     * SherpaModelManager.isValidModelDir already use, never a name heuristic.
     */
    fun recognizedVariantForSavedPath(modelPath: String?): CatalogVariant? =
        modelPath?.takeUnless { it.isBlank() }
            ?.let { p -> variantByDirName(java.io.File(p).name) }

    /** The default variant: flags.defaultVariant if declared, else the first. */
    val defaultVariant: CatalogVariant get() = flags.defaultVariant?.let(::variant) ?: variants.first()

    /** Effective language set: entry-level, or a variant's when it declares its own. */
    fun languagesFor(variant: CatalogVariant): List<String> =
        variant.languages.ifEmpty { languages }
}
