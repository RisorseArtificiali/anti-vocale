package com.antivocale.app.data

/**
 * HuggingFace resolve-URL grammar shared by the built-in model downloaders
 * and catalog sources (the external importer's [HuggingFaceRepoListing]
 * keeps its own apiBase seam and always receives a split repoId).
 *
 * A catalog `repo` value is `owner/name` optionally followed by a subpath
 * inside the repo (`owner/name/dir/...`; the GigaAM v4 built-in is the
 * first carrying one). The resolve URL keeps the repo id intact and joins
 * the subpath AFTER `/resolve/main/`: naively interpolating the whole
 * string puts the subpath before the branch segment and HuggingFace
 * answers 404 (v1.18.0's GigaAM v4 download, caught by the daily catalog
 * sweep the day the release shipped).
 */
object HfUrls {
    private const val BASE = "https://huggingface.co"

    /**
     * `owner/name[/subpath]` -> the repo's BROWSE url: the model-card page
     * for a plain repo, the file tree for a subpath one (TASK-1179's Models
     * tab info sheet). Same segment grammar as [fileUrl].
     */
    fun browseUrl(repo: String): String {
        val segments = repo.trim('/').split('/').filter { it.isNotEmpty() }
        require(segments.size >= 2) {
            "huggingface repo must be owner/name: '$repo'"
        }
        val repoId = segments.take(2).joinToString("/")
        val subpath = segments.drop(2).joinToString("/")
        return if (subpath.isEmpty()) "$BASE/$repoId" else "$BASE/$repoId/tree/main/$subpath"
    }

    /** `owner/name[/subpath]` + bare file name -> the canonical resolve URL. */
    fun fileUrl(repo: String, fileName: String): String {
        val segments = repo.trim('/').split('/').filter { it.isNotEmpty() }
        require(segments.size >= 2) {
            "huggingface repo must be owner/name: '$repo'"
        }
        val repoId = segments.take(2).joinToString("/")
        val subpath = segments.drop(2).joinToString("/")
        val path = if (subpath.isEmpty()) fileName else "$subpath/$fileName"
        return "$BASE/$repoId/resolve/main/$path"
    }
}
