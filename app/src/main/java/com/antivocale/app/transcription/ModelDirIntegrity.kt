package com.antivocale.app.transcription

import com.antivocale.app.data.catalog.CatalogVariant
import com.antivocale.app.data.download.DownloadedModelIntegrity
import com.antivocale.app.data.download.HashVerifier
import com.antivocale.app.data.download.PinHeals
import com.antivocale.app.data.download.RevisionAcceptanceStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * TASK-479 / GH #88: content-level model-dir validation at LOAD time.
 *
 * The existing checks catch incompleteness (presence, `.size` sidecar) but not
 * corruption: a file whose length matches the sidecar but whose bytes are
 * garbage (interrupted write, bit rot, a bad resume) reaches the native
 * OfflineRecognizer, which aborts the whole process with "Protobuf parsing
 * failed", and every retry re-aborts on the same file. This object adds the
 * content layer on top:
 *
 * - structural checks for every file (ONNX header byte, size floors), shared
 *   with the download-time pass ([DownloadedModelIntegrity]);
 * - SHA-256 verification for files the catalog pins (exact, catches same-length
 *   corruption; costs ~1-2 s per GB on device during a load that already takes
 *   seconds).
 *
 * TASK-482: the pin pass is shared with the external-model backend
 * ([verifyPins]) and its verdicts are cached per (path, length,
 * lastModified, accepted-sha set)
 * so a re-initialize (keep-alive unload, backend switch, benchmark) does not
 * re-hash ~862MB on the request hot path; the boundary lives on
 * [PinVerdictCache].
 *
 * TASK-1226 slice 1: catalog-backed gates accept the file's SHIPPED-PIN
 * HISTORY ([acceptablePinSets]: the current pin, possibly the PinHeals
 * overlay replacement, then the superseded revisions), so an install made
 * on an older shipped pin keeps loading when the catalog re-pins; bytes
 * matching no accepted sha fail exactly as before. Download and completion
 * checks stay latest-only (their callers build single-sha maps).
 *
 * [verify] is pure I/O (no Android types) so the decision is unit-testable;
 * the caller owns the failure UX and the heal.
 */
object ModelDirIntegrity {

    /**
     * One file that failed verification, with the human-readable reason.
     * [unreadable] marks a READ failure (transient IO), not a corruption
     * verdict: callers must not route it into a heal that deletes the files
     * (TASK-482 review: a healthy dir deleted over an EIO).
     */
    data class Failure(val file: File, val reason: String, val unreadable: Boolean = false)

    /**
     * TASK-482: remembers which files already passed the SHA-pin check, one
     * entry per path holding the (length, lastModified, accepted-shas)
     * descriptor it verified (so a stats change or a different acceptance
     * set re-verifies, and no superseded generation accumulates). CONSCIOUS
     * BOUNDARY (the measured decision the task asked for): same-length bit
     * rot that also preserves mtime after one clean verify stays undetected
     * until the next process start, exactly the marker-sidecar boundary the
     * unpinned-file test below documents; the alternative (re-hashing every
     * load) costs 1.7-3.4s per reload of the default model.
     */
    class PinVerdictCache {
        private val verified = ConcurrentHashMap<String, String>()

        private fun descriptor(f: File, accepted: List<String>) =
            "${f.length()}:${f.lastModified()}:${accepted.joinToString(",")}"

        fun isVerified(f: File, accepted: List<String>): Boolean =
            verified[f.path] == descriptor(f, accepted)

        fun rememberVerified(f: File, accepted: List<String>) {
            verified[f.path] = descriptor(f, accepted)
        }
    }

    /** Shared default: verdicts live once per process. */
    private val defaultPinCache = PinVerdictCache()

    /**
     * The gate with single-sha pins (an external record's import-time pins,
     * a hand-built map): each sha is the file's one accepted revision.
     * Catalog variants must NOT go through this adapter - it narrows
     * acceptance to one sha; they compose [healedAcceptablePinSets] and
     * [verifyAccepted] instead. Missing files are the completeness layer's
     * job, not a gate failure.
     */
    fun verify(
        dir: File,
        pins: Map<String, String>,
        pinCache: PinVerdictCache = defaultPinCache,
    ): List<Failure> = verifyAccepted(dir, pins.mapValues { listOf(it.value) }, pinCache)

    /**
     * TASK-1226 slice 1: the gate with a per-file acceptance set, the
     * catalog-backed form ([acceptablePinSets] output): a file passes when
     * its bytes match ANY accepted sha, newest revision first.
     */
    fun verifyAccepted(
        dir: File,
        pinSets: Map<String, List<String>>,
        pinCache: PinVerdictCache = defaultPinCache,
    ): List<Failure> {
        val structural = runCatching {
            DownloadedModelIntegrity.validate(dir)
        }.getOrElse { e ->
            // An unreadable dir at load time is a completeness failure, not a
            // crash out of the Result contract (review F5).
            return listOf(Failure(dir, "unreadable: ${e.message}", unreadable = true))
        }.map { Failure(it.file, it.reason, it.unreadable) }
        return (structural + verifyPinsAccepted(dir, pinSets, pinCache)).distinctBy { it.file.path }
    }

    /**
     * The variant's sha-pinned files as a name-to-sha map (the CURRENT
     * revisions only; the load gates overlay this with PinHeals and feed
     * the result to [acceptablePinSets]). TASK-1177: the ONE builder,
     * shared by the llm lane's pin gate (the sherpa loader's inline copy
     * was consolidated onto it by TASK-1226; the downloader keeps its own
     * latest-only build by design, the completion check's contract).
     */
    fun pinnedFiles(variant: CatalogVariant): Map<String, String> =
        variant.files.filter { it.sha256 != null }.associate { it.name to it.sha256!! }

    /**
     * TASK-1226 slice 1: the load gate's acceptance map for a catalog
     * variant - each pinned file's acceptable shas, newest revision first:
     * [latest] (the catalog's current pin, possibly a gate-supplied
     * replacement) then the shipped history. A working install made on an
     * older shipped pin keeps passing. The per-file rule derives through
     * [CatalogFile.acceptableShas], its one home.
     */
    fun acceptablePinSets(
        variant: CatalogVariant,
        latest: Map<String, String> = pinnedFiles(variant),
    ): Map<String, List<String>> = buildMap {
        for (f in variant.files) {
            val accepted = f.acceptableShas(latest[f.name])
            if (accepted.isNotEmpty()) put(f.name, accepted)
        }
    }

    /**
     * TASK-1226 slice 1: the composition BOTH catalog-backed load gates
     * consume - the current pins with this device's PinHeals replacements
     * applied, then the shipped history - so a third gate copies the right
     * sequence instead of re-deriving it. Pure: the heal-store init stays
     * with the call sites (they own the Context).
     *
     * TASK-1226 slice 3: the acceptance store's rows join ADDITIVELY
     * (newest first, before the current pin): a revision the user accepted
     * through the update flow keeps loading, and the OLD revision keeps
     * loading while the update is in flight (the current pin and the
     * history stay in the set). The probe baseline derives through this
     * SAME composition, so it can never re-offer what a gate accepts. The
     * store init rides the same call-site rule as PinHeals.
     */
    fun healedAcceptablePinSets(
        variant: CatalogVariant,
        latest: Map<String, String> = pinnedFiles(variant),
    ): Map<String, List<String>> {
        val healed = acceptablePinSets(variant, PinHeals.overlay(variant.dirName, latest))
        val accepted = RevisionAcceptanceStore.acceptedFor(variant.dirName)
        if (accepted.isEmpty()) return healed
        return healed.mapValues { (name, shas) ->
            val extra = accepted[name] ?: return@mapValues shas
            (extra.asReversed() + shas).distinct()
        }
    }

    /**
     * Verifies [dir] against [variant], history-aware. TEST-FACING
     * convenience: it does NOT apply the PinHeals overlay (the production
     * gates compose [healedAcceptablePinSets] so a healed dir keeps
     * loading); a production caller must not use it. Returns the failures
     * (empty = healthy). Files with extensions other than .onnx/.txt are
     * not content-checked here; their existence is the completeness
     * layer's job ([CatalogModelValidator]).
     */
    fun verify(
        dir: File,
        variant: CatalogVariant,
        verifyPins: Boolean = true,
        pinCache: PinVerdictCache = defaultPinCache,
    ): List<Failure> = verifyAccepted(
        dir,
        if (verifyPins) acceptablePinSets(variant) else emptyMap(),
        pinCache,
    )

    /**
     * TASK-482 review: the gate's verdict, pre-split so every caller reads
     * the SAME readability semantics: [unreadable] must never route into a
     * heal that deletes files (a transient IO failure is not corruption);
     * [corrupt] is the content verdict the heals act on. Lives here, beside
     * the flag it splits on, so the two backends cannot diverge on it.
     */
    data class Verdict(val unreadable: List<Failure>, val corrupt: List<Failure>) {
        val anyFailure: Boolean get() = unreadable.isNotEmpty() || corrupt.isNotEmpty()
    }

    fun split(failures: List<Failure>): Verdict = Verdict(
        failures.filter { it.unreadable },
        failures.filterNot { it.unreadable },
    )

    /**
     * TASK-482: the SHA-pin half of the gate with single-sha pins, exposed
     * for the pin-map contract test. Missing files are the completeness
     * layer's job, not a pin failure.
     */
    fun verifyPins(
        dir: File,
        pins: Map<String, String>,
        pinCache: PinVerdictCache = defaultPinCache,
    ): List<Failure> = verifyPinsAccepted(dir, pins.mapValues { listOf(it.value) }, pinCache)

    /**
     * The SHA-pin half of the gate over acceptance sets: a file passes
     * when its bytes match ANY accepted sha (newest first). Missing files
     * are the completeness layer's job, not a pin failure.
     */
    fun verifyPinsAccepted(
        dir: File,
        pinSets: Map<String, List<String>>,
        pinCache: PinVerdictCache = defaultPinCache,
    ): List<Failure> =
        pinSets.mapNotNull { (name, accepted) ->
            val onDisk = File(dir, name)
            if (!onDisk.isFile) return@mapNotNull null
            if (pinCache.isVerified(onDisk, accepted)) return@mapNotNull null
            val actual = runCatching { HashVerifier.sha256(onDisk) }.getOrNull()
                ?: return@mapNotNull Failure(onDisk, "unreadable", unreadable = true)
            if (accepted.none { actual.equals(it, ignoreCase = true) }) {
                Failure(onDisk, "SHA-256 mismatch (pinned ${accepted.first()}; " +
                    "${accepted.size} shipped revision(s) accepted)")
            } else {
                pinCache.rememberVerified(onDisk, accepted)
                null
            }
        }
}
