package com.antivocale.app.data.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * TASK-1226 slice 2 (AC#3, RICONOSCERE): the revision probe that learns
 * upstream republished a model's bytes WITHOUT downloading the model.
 *
 * The mechanism, verified against the live Hub on 2026-12-26 with one
 * tokenless HEAD on a catalog file: a HEAD on the file's
 * /resolve/&lt;rev&gt;/&lt;path&gt; URL that does NOT follow the redirect
 * off the Hub host receives the file's metadata on the redirect response
 * itself (huggingface_hub reads the same headers through
 * X-Linked-Etag / X-Linked-Size / X-Repo-Commit). For LFS files the
 * X-Linked-Etag IS the sha256 of the content, byte-identical to the
 * sha256 our catalogs pin, so the probe compares it against the slice-1
 * acceptable-sha set (current pin plus shipped history) instead of
 * fetching gigabytes.
 *
 * PRIVACY CONTRACT (binding): the probe never fires in the background,
 * at startup, from a collector, or from init. Slice 2 ships it UNHOOKED
 * (no production construction; a tripwire test pins that) because the
 * Models tab and the model page carry no explicit user refresh action
 * yet. Slice 3 fires it only from that gesture. The request is a HEAD
 * with no body to the same host the model already downloads from, and
 * carries no Authorization header, no token, no cookies, and no device
 * or user identifiers: gated repos answer 401, which maps to
 * [RevisionProbeResult.Unknown], so the probe never even reveals
 * whether the user holds a token.
 */
sealed class RevisionProbeResult {
    /** The branch serves bytes the acceptable set already admits: the current pin or a history row. */
    object Unchanged : RevisionProbeResult()

    /**
     * The branch serves bytes no acceptable pin accounts for: upstream
     * republished the file. [sizeBytes] is null when the response carried
     * no usable size; [contentId] is the remote content sha256.
     */
    data class NewRevision(val sizeBytes: Long?, val contentId: String) : RevisionProbeResult()

    /**
     * No verdict: network failure, timeout, auth wall, missing headers, an
     * identifier that cannot compare with sha256 pins, or nothing pinned to
     * compare against. Silent by contract: changes nothing, writes nothing.
     */
    object Unknown : RevisionProbeResult()
}

/**
 * The pure core of the revision probe: remote metadata plus the slice-1
 * acceptable-sha list decide the verdict, with no network and no clock.
 * Callers derive the sha list from the SAME set each lane's load gate
 * verifies against, so the probe can never offer what a gate would reject
 * or hide what a gate accepts: built-in variants go through
 * [com.antivocale.app.transcription.ModelDirIntegrity.healedAcceptablePinSets]
 * (the PinHeals overlay first, then the shipped history), imported
 * external/community models through their RECORD's own import-time file
 * pins (what [com.antivocale.app.transcription.ExternalSherpaBackend]
 * hands [com.antivocale.app.transcription.ModelDirIntegrity.verify]; the
 * record pins the actual imported bytes and never consults the catalog).
 */
object RevisionProbe {

    /** An immutable commit revision segment: sha1 (40 hex) or sha256 (64 hex) repos alike. */
    private val COMMIT_REVISION = Regex("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}")

    /** What one HEAD learned about the branch's current bytes for a file. */
    data class RemoteFileMetadata(
        /** The 64-hex content sha256 when the response exposed one, else null. */
        val contentSha256: String?,
        /** The file's byte size when the response exposed one, else null. */
        val sizeBytes: Long?,
    )

    /**
     * Decides the probe verdict. A content sha matching ANY acceptable sha
     * (current pin or shipped history row) is [RevisionProbeResult.Unchanged]:
     * an install on those bytes keeps loading, so there is nothing to offer.
     * A sha matching none is [RevisionProbeResult.NewRevision] regardless of
     * size (equal size with a different identifier is still a new revision).
     * A missing or blank identifier, or an empty acceptable list, is
     * [RevisionProbeResult.Unknown]: without something to compare against
     * the probe must stay silent rather than guess.
     */
    fun evaluate(metadata: RemoteFileMetadata, acceptableShas: List<String>): RevisionProbeResult {
        val sha = metadata.contentSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: return RevisionProbeResult.Unknown
        if (acceptableShas.isEmpty()) return RevisionProbeResult.Unknown
        return if (acceptableShas.any { it.lowercase() == sha }) {
            RevisionProbeResult.Unchanged
        } else {
            RevisionProbeResult.NewRevision(metadata.sizeBytes, sha)
        }
    }

    /**
     * Normalizes an X-Linked-Etag header value into the bare lowercase
     * content sha256, or null when the value is not one. The server quotes
     * the sha (and may weak-quote it, W/"..."), so quotes and the W/ prefix
     * are stripped like huggingface_hub's own etag normalization. Anything
     * that is not exactly 64 hex characters is rejected: a plain ETag is a
     * git blob oid or a CDN id, never the sha256 our pins carry, and
     * comparing it would report a false update on every github-raw or
     * non-LFS community entry (decision D7 in the task notes).
     */
    fun parseContentSha256(xLinkedEtag: String?): String? {
        var value = xLinkedEtag?.trim() ?: return null
        if (value.isEmpty()) return null
        if (value.startsWith("W/")) value = value.substring(2)
        value = value.removePrefix("\"").removeSuffix("\"")
        if (value.length != 64) return null
        if (value.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
        return value.lowercase()
    }

    /**
     * The BRANCH form of a resolve URL: the revision segment after
     * /resolve/ is rewritten to main, everything else (host, repo, subpath,
     * query) preserved. Probing the branch is what can discover a
     * republish; probing an immutable resolve/&lt;sha&gt; pin would
     * trivially re-answer the pin forever. Built-in entries already
     * download from resolve/main (HfUrls.fileUrl), so for them the branch
     * form is the download URL itself. Rewriteable revisions are main and
     * a commit sha (40-hex sha1 or 64-hex sha256 repos alike): a tag or a
     * named branch pins a MOVABLE reference whose bytes the install never
     * guaranteed, so rewriting it to main would compare against the wrong
     * baseline and could report a spurious new revision; those, like URLs
     * with no /resolve/&lt;revision&gt;/&lt;path&gt; shape at all
     * (github-raw and plain CDN URLs), return null and the probe verdict
     * stays [RevisionProbeResult.Unknown].
     *
     * SLICE 3 CONSUMMATION WARNING: for a deliberately commit-pinned entry
     * (the TASK-1292 freeze), a NewRevision verdict means upstream's
     * branch moved PAST the pin; the offered revision downloads from this
     * branch URL, never from the entry's frozen URL, whose bytes can only
     * ever re-verify the old pin (the 2fb3dd1b update-loop class otherwise
     * re-opens).
     */
    fun branchUrl(url: String): String? {
        val base = url.substringBefore('?')
        val query = if (base.length == url.length) "" else url.substring(base.length)
        val marker = "/resolve/"
        val markerAt = base.indexOf(marker)
        if (markerAt < 0) return null
        val afterMarker = base.substring(markerAt + marker.length)
        val pathAt = afterMarker.indexOf('/')
        if (pathAt < 0) return null
        val revision = afterMarker.substring(0, pathAt)
        if (revision != "main" && !COMMIT_REVISION.matches(revision)) return null
        return base.substring(0, markerAt + marker.length) + "main" +
            afterMarker.substring(pathAt) + query
    }

    /**
     * TASK-1226 slice 3: the ONE derivation of a catalog file's branch url -
     * the file's own url when the entry declares one, else the variant
     * source's resolve url, rewritten to the branch form by [branchUrl].
     * The probe (what the gesture offers) and the update runner (what the
     * download fetches) MUST derive through this same helper: the
     * probe-offers-what-the-gate-accepts contract collapses the moment the
     * two derivations drift apart. Null = no comparable/fetchable branch
     * form (the caller stays silent on the probe side, fails fast on the
     * download side).
     *
     * TASK-1409: a VARIANT-level url source pinned to a commit revision
     * (the TinyASR pack: the template resolves at a frozen commit, never
     * main) has NO branch form on purpose: the update flow does not
     * understand gunzip entries (the twin swap replaces the archives, not
     * the unpacked bytes the gate pins), and the maintainer's pin says
     * this app version ships exactly those bytes. File-level urls
     * (external manifests) keep the TASK-1226 rewrite.
     */
    fun branchUrlFor(
        variant: com.antivocale.app.data.catalog.CatalogVariant,
        file: com.antivocale.app.data.catalog.CatalogFile,
    ): String? {
        val resolveUrl = file.url
            ?: run {
                val u = runCatching { variant.source.resolveUrl(file.name) }.getOrNull()
                    ?: return null
                if (variant.source.isUrlTemplate && COMMIT_REVISION.containsMatchIn(u)) null else u
            }
            ?: return null
        return branchUrl(resolveUrl)
    }
}

/**
 * The network executor: one HEAD, no body, no redirect off the origin
 * host (the metadata rides the redirect response itself; following it
 * would both hide the headers and send the request to a second host the
 * download contract never names). Every failure arm, network error,
 * timeout, any status other than a direct 200 or a redirect in the
 * 301..308 band, and a malformed URL collapses to a null metadata result,
 * which the pure core reads as [RevisionProbeResult.Unknown]: silent,
 * changing nothing (decision D8).
 *
 * Reuses the app's OkHttp lane (the same client family
 * HuggingFaceApiClient and HuggingFaceRepoListing ride); the constructor
 * seam lets slice 3 inject the AppModule singleton so timeouts and the
 * connection pool stay shared. No new dependency.
 */
class RevisionProbeClient(
    client: OkHttpClient = OkHttpClient(),
) {
    private val noRedirects: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .build()

    /**
     * Fetches the branch metadata for one file URL, or null when anything
     * at all went wrong. Sends only what a bare OkHttp call sends (the
     * default User-Agent and Accept-Encoding): no Authorization, no token,
     * no cookies. Callers must invoke this only from an explicit user
     * gesture (slice 3) and derive the URL through
     * [RevisionProbe.branchUrl].
     */
    suspend fun fetchMetadata(url: String): RevisionProbe.RemoteFileMetadata? =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder().url(url).head().build()
                noRedirects.newCall(request).execute().use { response ->
                    val code = response.code
                    if (code != 200 && code !in 301..308) return@withContext null
                    RevisionProbe.RemoteFileMetadata(
                        contentSha256 = RevisionProbe.parseContentSha256(
                            response.headers[HEADER_X_LINKED_ETAG]),
                        sizeBytes = response.headers[HEADER_X_LINKED_SIZE]?.toLongOrNull()
                            ?: response.headers[HEADER_CONTENT_LENGTH]?.toLongOrNull()
                                ?.takeIf { code == 200 },
                    )
                }
            } catch (e: IOException) {
                null
            } catch (e: IllegalArgumentException) {
                null
            }
        }

    private companion object {
        const val HEADER_X_LINKED_ETAG = "X-Linked-Etag"
        const val HEADER_X_LINKED_SIZE = "X-Linked-Size"
        const val HEADER_CONTENT_LENGTH = "Content-Length"
    }
}
