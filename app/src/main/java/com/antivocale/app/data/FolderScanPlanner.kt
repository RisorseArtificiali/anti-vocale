package com.antivocale.app.data

import com.antivocale.app.util.SharedAudioHandler

/**
 * TASK-741 (GH #125) slice 1: the pure decision core of the scheduled
 * folder watch. Given one scan's listing of a user-picked recorder folder
 * and the snapshot the previous scans built, it decides which files to
 * enqueue, which to hold for a stability check, and what the next snapshot
 * is. No Android types: the worker maps DocumentFile children to [Child]
 * and feeds this, so the whole policy is JVM-unit-testable.
 *
 * POLICY (the contract the worker and the tests pin):
 *  - FIRST SIGHT of a file is never enqueued: a recorder still writing the
 *    file would be transcribed truncated. The file enters the snapshot as
 *    seen-but-unenqueued and becomes eligible once a LATER scan sees the
 *    same name with the same size (the recorder finished). Stability is
 *    SIZE-ONLY; [Child.lastModified] is carried for enqueue-time logging
 *    and routing, never for a policy decision.
 *  - A size change between sightings resets the wait (the file was still
 *    growing); the new size becomes the wait baseline.
 *  - Enqueued files are deduped by NAME within the retention window: a
 *    renamed file re-enters the stability wait and re-transcribes (the
 *    task's documented rename risk; content-hashing every file would cost
 *    more than the occasional duplicate transcription). Vanished files
 *    drop their unenqueued entries but KEEP their enqueued entries (a
 *    moved-out-and-back file must not re-transcribe), subject to the
 *    retention cap.
 *  - A TERMINAL PRE-COPY REFUSAL is an enqueued-class fact scoped to the
 *    backend whose gate refused, and to the model where the verdict
 *    keyed on one (the scoping rule lives on [FileSnapshot.refusedByModel]):
 *    while that selection holds the entry is settled like any enqueued
 *    fact, but a scan planned under a DIFFERENT selected selection
 *    re-arms it into the stability check (the refused-files notification
 *    tells the user to switch to an auto-splitting model; this rule is
 *    what makes that advice do something). A null/blank
 *    [selectedBackendId] keeps refusals settled: with no backend
 *    configured the re-offer would only cycle the copy-and-fail churn.
 *  - Files that vanished from the listing drop out of the snapshot (their
 *    enqueued facts survive per the rule above).
 *  - At most [batchCap] files enqueue per run (huge folders drain over
 *    successive runs); the deferred rest stay eligible for the next scan.
 *    STARVATION JUDGMENT (the TASK-1130 stable/volatile split's residual):
 *    a worker-demoted retry (a VOLATILE duration refusal) re-enters the
 *    eligible pool in LISTING ORDER, so enough of them ahead of the
 *    folder can hold the cap while memory pressure persists. Accepted,
 *    not fixed: a STABLE refusal leaves the pool entirely (its
 *    never-again stamp, scoped to the refusing backend), the volatile
 *    refusal itself clears when memory
 *    recovers (the ceiling rises to the heap-only bound), and a pinned
 *    scan's cost per file is one metadata probe, no staging copy.
 *    Demoting refused-retry files behind fresh ones would need an attempt
 *    marker on [FileSnapshot] (store schema churn) to reorder inside a
 *    transient window; revisit only if a sustained-pressure folder is
 *    actually observed starving.
 *
 * WORKER DUTIES the planner cannot enforce (slice 3 owns them; named here
 * so they are contract, not folklore):
 *  - Overlapping scans of the SAME folder must not run: the read side of
 *    the store's snapshot sits OUTSIDE its mutation mutex, so two scans
 *    planning from one base snapshot both enqueue the same stable files
 *    and the second write erases the first's dedup facts (double
 *    transcription). The worker serializes per folder with an in-process
 *    mutex (a periodic run and a manual scan-now cannot share a periodic
 *    unique slot without replacing the schedule); the store dedupes
 *    nothing across the read-plan-write window.
 *  - An EMPTY OR FAILED listing is scan-abandoned: keep the previous
 *    snapshot verbatim and retry later. Feeding a provider error in as an
 *    empty list would wipe the awaiting entries and force every file back
 *    through the stability wait (or worse, mass re-enqueue after retention
 *    churn). Only a listing the worker actually read may become a Plan.
 *  - [Plan.nextSnapshot] stamps every enqueued file with this run's [now].
 *    A file whose InferenceEnqueue outcome was [com.antivocale.app.service.InferenceEnqueue.Outcome.Failed]
 *    must have its new snapshot entry DEMOTED to enqueuedAt = null before
 *    persisting: the entry stays (so the next scan reads it as a stable
 *    second sight, not a first sight) and retries in ONE scan. A fallback
 *    notification counts as enqueued: TASK-500's trampoline preserves the
 *    full request.
 */
object FolderScanPlanner {

    /** One scanned child; name is unique within a folder listing. */
    data class Child(val name: String, val size: Long, val lastModified: Long)

    data class Plan(
        /** Stable, unenqueued files the worker should enqueue this run. */
        val toEnqueue: List<Child>,
        /** First-sight or grown files now recorded for the stability check. */
        val awaitingStability: List<Child>,
        /** The full replacement snapshot for this folder. */
        val nextSnapshot: List<FileSnapshot>,
        /** True when [toEnqueue] hit the cap and eligible files remain. */
        val morePending: Boolean,
    )

    const val DEFAULT_BATCH_CAP = 20
    const val DEFAULT_PROCESSED_RETENTION = 1000

    /** Audio-only containers; the video containers come from the share
     *  flow's set (the audio track is extracted at decode time), so the
     *  two surfaces cannot drift on what counts as input. */
    // Deliberately excludes wma/aiff/aif: the decode path is
    // MediaExtractor-only, and it has no ASF or AIFF demuxer - an
    // autonomous scan must not enqueue files that are guaranteed to fail.
    private val AUDIO_ONLY_EXTENSIONS = setOf(
        "m4a", "m4b", "aac", "mp3", "wav", "opus", "ogg", "oga", "amr", "flac",
    )

    val AUDIO_EXTENSIONS = AUDIO_ONLY_EXTENSIONS + SharedAudioHandler.VIDEO_EXTENSIONS

    fun isAudioName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in AUDIO_EXTENSIONS
    }

    fun plan(
        children: List<Child>,
        previous: List<FileSnapshot>,
        now: Long,
        batchCap: Int = DEFAULT_BATCH_CAP,
        processedRetention: Int = DEFAULT_PROCESSED_RETENTION,
        /** The backend a folder-watch request would run on now (the
         *  re-arm signal for refused entries; see the policy header). */
        selectedBackendId: String? = null,
        /** The model that backend's gate verdict keys on now (the
         *  stamp-side scoping rule and its null semantics live on
         *  [FileSnapshot.refusedByModel]). */
        selectedModelPath: String?,
    ): Plan {
        require(batchCap > 0) { "batchCap must drain (was $batchCap)" }
        require(processedRetention > 0) { "processedRetention must keep facts (was $processedRetention)" }
        val prevByName = previous.associateBy { it.name }
        val eligible = mutableListOf<Child>()
        val awaiting = mutableListOf<Child>()
        val enqueuedKept = mutableListOf<FileSnapshot>()

        for (child in children.filter { isAudioName(it.name) }) {
            val prev = prevByName[child.name]
            when {
                // Settled: handed over, or refused under the selection
                // that still holds (see [FileSnapshot.settledUnder]).
                // Keep the fact, never re-enqueue.
                prev != null && prev.settledUnder(selectedBackendId, selectedModelPath) -> enqueuedKept += prev
                // Second sight, size unchanged since the previous scan
                // (including a re-armed refusal under a new backend): the
                // writer is done, the file is eligible.
                prev != null && prev.size == child.size -> eligible += child
                // First sight, or the size moved since the last scan.
                else -> awaiting += child
            }
        }

        // A snapshot entry carries exactly what the policy re-reads next
        // scan: the identity (name) and the stability baseline (size).
        fun Child.snap(enqueuedAt: Long?) = FileSnapshot(name, size, enqueuedAt)

        val capped = eligible.take(batchCap)
        // Cap-deferred and first-sight files share the seen-unenqueued
        // shape; the deferred ones re-enter the eligible pool next scan
        // instead of restarting the stability wait.
        val unprocessed = awaiting + eligible.drop(batchCap)
        // Enqueued facts of files no longer in the listing survive here:
        // the moved-out-and-back rule. The retention cap bounds ONLY these
        // vanished facts (present files' facts are bounded by the folder
        // itself): capping present facts would re-transcribe the tail of a
        // big folder forever, scan after scan (741 review F1).
        val vanishedFacts = previous.filter { it.enqueuedAt != null && it.name !in childNames(children) }
            .sortedBy { it.enqueuedAt!! }
        val keptVanished = vanishedFacts.takeLast((processedRetention - enqueuedKept.size).coerceAtLeast(0))
        val kept = enqueuedKept + keptVanished

        return Plan(
            toEnqueue = capped,
            awaitingStability = awaiting,
            nextSnapshot = kept + capped.map { it.snap(now) } + unprocessed.map { it.snap(null) },
            morePending = eligible.size > capped.size,
        )
    }

    private fun childNames(children: List<Child>) = children.mapTo(mutableSetOf()) { it.name }
}

/**
 * The per-folder dedup snapshot (one JSON list per watched folder; see the
 * store in slice 2). Only the fields the policy re-reads survive here;
 * enqueue-time logging reads [FolderScanPlanner.Child] instead.
 */
data class FileSnapshot(
    val name: String,
    val size: Long,
    val enqueuedAt: Long?,
    /**
     * The backend whose pre-copy gate terminally refused this file (null
     * for a normal enqueue, and for refusals recorded before the field
     * existed). The re-arm rule's input: a scan planned under a different
     * selected backend re-offers the file (see the planner's policy
     * header); a re-armed entry that enqueues under the new backend is
     * stamped like any enqueue, and one the new backend also refuses is
     * re-stamped with THAT backend's id.
     */
    val refusedBy: String? = null,
    /**
     * The model the refusing verdict keyed on, beside [refusedBy]. THE
     * CANONICAL MODEL RULE (the planner's other mentions point here): the
     * llm row's gate verdict moves with the SELECTED model
     * (requiresVadAlignedChunkingFor), so a duration refusal under that
     * row must carry the gate-resolved path or a model-only flip inside
     * the backend keeps every refused file settled; every other row's
     * verdict is id-shaped and stamps null, as does the llm row's
     * model-independent byte-bound class (and llm refusals recorded
     * before the field existed). A NULL stamp model is
     * model-independent: [settledUnder] settles it under ANY selected
     * model, while a non-null one settles only under its equal.
     */
    val refusedByModel: String? = null,
) {
    /**
     * Whether this entry holds its never-again mark under the given
     * selected backend and model: a normal enqueue always holds; a
     * refusal holds while the same backend stays selected, its model
     * half comparing per [refusedByModel] (a null/blank backend
     * selection keeps it settled: nothing can run, so re-offering would
     * only churn). False for any entry without a mark (an awaiting
     * baseline).
     */
    internal fun settledUnder(selectedBackendId: String?, selectedModelPath: String?): Boolean =
        enqueuedAt != null &&
            (refusedBy == null || selectedBackendId.isNullOrBlank() ||
                (refusedBy == selectedBackendId &&
                    (refusedByModel == null || refusedByModel == selectedModelPath)))
}
