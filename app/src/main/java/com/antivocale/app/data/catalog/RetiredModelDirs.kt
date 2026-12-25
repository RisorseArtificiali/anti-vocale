package com.antivocale.app.data.catalog

import java.io.File

/**
 * TASK-1223: the frozen registry of retired model artifacts. The gemma-3n
 * catalog variants are gone from [BundledCatalog] (and so from every card,
 * download lane and valid-dirname set derived from it), but installed copies
 * survive on disk and must keep loading: the llm lane's
 * [com.antivocale.app.transcription.LlmTranscriptionBackend.verifyCatalogPins]
 * gate self-selects on a catalog dirName match, so a dir named for a retired
 * variant is ungated exactly like the legacy flat layout.
 *
 * APPEND-ONLY CONTRACT: a name in this file is NEVER removed and never
 * renamed once it lands here. Two consumers rely on that forever:
 * the orphan-dir cleaner ([com.antivocale.app.transcription.cleanOrphanedModelDirs])
 * unions these dir names into its valid set so a sweep never deletes a
 * retired install, and the one-time notice scan matches retired artifacts
 * by these exact names. Dropping a name would reclassify a user's multi-GB
 * install as an orphan and delete it at the next startup sweep; the frozen
 * set is pinned by RetiredModelDirsTest, which fails red on any change to
 * the literals.
 *
 * The display literals are the product names in English on purpose: they
 * appear in the notice's machine-facing SPI output and as the artifact
 * identity next to localized copy, never as UI prose (the strings hold
 * their own localized sentences).
 */
object RetiredModelDirs {

    /** The llm entry's storage dir under filesDir; the same literal the
     *  downloader and the refresh path use (catalog entries carry it as
     *  storageDir, the enum lane hard-codes it). Cross-reference: this must
     *  stay in step with the bundled catalog's llm entry "storageDir" and
     *  ModelViewModel.refreshGemmaEntry's identical "models" fallback, or
     *  the scan and the free action read a directory the catalog no longer
     *  fills. */
    const val MODELS_SUBDIR = "models"

    /** One frozen retired artifact: its on-disk shape and its English
     *  product-name literal (machine-facing identity, never UI prose). */
    data class RetiredSpec(val isDirectory: Boolean, val displayName: String)

    /**
     * The frozen registry, keyed by artifact base name. THE append point:
     * a new retirement appends exactly one entry here and every derived
     * view (the dir-name set the cleaner unions, the flat-file set the
     * scan matches, the delete boundary, the display names) follows it,
     * so a future append cannot drift between copies.
     */
    private val retiredSpecs: Map<String, RetiredSpec> = mapOf(
        "gemma-3n-e2b" to RetiredSpec(isDirectory = true, displayName = "Gemma 3n E2B"),
        "gemma-3n-e4b" to RetiredSpec(isDirectory = true, displayName = "Gemma 3n E4B"),
        "gemma-3n-E2B-it-int4.litertlm" to RetiredSpec(isDirectory = false, displayName = "Gemma 3n E2B"),
        "gemma-3n-E4B-it-int4.litertlm" to RetiredSpec(isDirectory = false, displayName = "Gemma 3n E4B"),
    )

    /** Retired per-variant DIRECTORY names under [MODELS_SUBDIR]. Frozen. */
    val retiredDirNames: Set<String> get() = retiredSpecs.filterValues { it.isDirectory }.keys

    /** Retired FLAT-LAYOUT file names directly under [MODELS_SUBDIR] (the
     *  pre-fold layout legacy installs and the URL importer wrote; the
     *  orphan sweep lists directories only, so these survive the cleaner
     *  but lose every surface). Frozen. */
    val retiredFileNames: Set<String> get() = retiredSpecs.filterValues { !it.isDirectory }.keys

    /** Every retired artifact base name, dir or file: the delete boundary
     *  (a free action accepts only names from this set). */
    val allArtifactNames: Set<String> get() = retiredSpecs.keys

    /** English product name for a retired artifact name; falls back to the
     *  raw name so an unknown name stays honest instead of crashing. */
    fun displayNameFor(artifactName: String): String =
        retiredSpecs[artifactName]?.displayName ?: artifactName

    /** One retired artifact found on disk: its base name (the frozen-set
     *  key), its display literal, its layout shape and its byte size (0
     *  when the walk fails; the notice says "at least", the delete does
     *  not depend on it). */
    data class RetiredArtifact(
        val name: String,
        val displayName: String,
        val isDirectory: Boolean,
        val sizeBytes: Long,
    )

    /**
     * The pure notice scan over the llm storage dir: retired DIRECTORIES
     * named in [retiredDirNames] plus retired FLAT FILES named in
     * [retiredFileNames]. Sorted by name so a scripted trial sees a
     * stable order. Nothing here reads preferences or posts anything:
     * the notice policy ([shouldPostNotice]) and the post live with the
     * caller.
     */
    fun scan(modelsDir: File): List<RetiredArtifact> {
        if (!modelsDir.isDirectory) return emptyList()
        val found = mutableListOf<RetiredArtifact>()
        for ((name, spec) in retiredSpecs) {
            val target = File(modelsDir, name)
            val present = if (spec.isDirectory) target.isDirectory else target.isFile
            if (present) {
                found += RetiredArtifact(name, spec.displayName, spec.isDirectory, artifactSize(target))
            }
        }
        return found.sortedBy { it.name }
    }

    /**
     * The notice policy: post exactly while a retired artifact exists AND
     * no decision is recorded. The recorded choice is the one-time anchor
     * (a dismissal without a choice leaves the decision unset, so a later
     * scan may re-offer); the pure function is the whole offer-liveness
     * policy so the scan lane and its test cannot diverge: the lane posts
     * exactly when this says true and retires whatever stands otherwise
     * ([com.antivocale.app.receiver.RetiredModelNotice.evaluateStartupScan],
     * TASK-1276).
     */
    fun shouldPostNotice(found: List<RetiredArtifact>, recordedDecision: String?): Boolean =
        found.isNotEmpty() && recordedDecision == null

    /**
     * THE artifact-size definition: the recursive file-byte total for a
     * directory, the file length for a flat file, 0 when the walk fails
     * (sizing must never crash a scan; the copy then UNDERSTATES the size,
     * never overstates it). The free action's freed total reads the same
     * helper, so the notice's per-artifact size and the freed bytes cannot
     * disagree.
     */
    internal fun artifactSize(file: File): Long = runCatching {
        if (file.isDirectory) {
            file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        } else {
            file.length()
        }
    }.getOrDefault(0L)
}
