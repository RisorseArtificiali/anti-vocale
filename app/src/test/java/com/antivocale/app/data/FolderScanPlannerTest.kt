package com.antivocale.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-741 slice 1: the folder-watch decision policy. Every rule the worker
 * will rely on is pinned here: stability wait, size-change reset, processed
 * dedup, vanished-file cleanup, batch cap, retention eviction, and the
 * extension filter.
 */
class FolderScanPlannerTest {

    private fun child(name: String, size: Long = 100, mtime: Long = 1) =
        FolderScanPlanner.Child(name, size, mtime)

    private fun plan(
        children: List<FolderScanPlanner.Child>,
        previous: List<FileSnapshot> = emptyList(),
        now: Long = 1000,
        batchCap: Int = FolderScanPlanner.DEFAULT_BATCH_CAP,
        processedRetention: Int = FolderScanPlanner.DEFAULT_PROCESSED_RETENTION,
        selectedBackendId: String? = null,
        selectedModelPath: String? = null,
    ) = FolderScanPlanner.plan(children, previous, now, batchCap, processedRetention, selectedBackendId, selectedModelPath)

    @Test
    fun `first sight waits for stability instead of enqueuing`() {
        val p = plan(listOf(child("rec.m4a")))
        assertEquals(emptyList<FolderScanPlanner.Child>(), p.toEnqueue)
        assertEquals(listOf("rec.m4a"), p.awaitingStability.map { it.name })
        // the snapshot records the seen-but-unprocessed fact
        assertEquals(1, p.nextSnapshot.size)
        assertEquals(null, p.nextSnapshot.single().enqueuedAt)
    }

    @Test
    fun `second sight with unchanged size enqueues`() {
        val first = plan(listOf(child("rec.m4a", size = 42)))
        val second = plan(listOf(child("rec.m4a", size = 42)), first.nextSnapshot, now = 2000)
        assertEquals(listOf("rec.m4a"), second.toEnqueue.map { it.name })
        assertEquals(2000L, second.nextSnapshot.single().enqueuedAt)
        assertFalse(second.morePending)
    }

    @Test
    fun `a size change between sightings resets the wait`() {
        val first = plan(listOf(child("rec.m4a", size = 42)))
        val grown = plan(listOf(child("rec.m4a", size = 60)), first.nextSnapshot, now = 2000)
        assertEquals(emptyList<FolderScanPlanner.Child>(), grown.toEnqueue)
        assertEquals(60L, grown.nextSnapshot.single().size)
        // stability against the NEW baseline enqueues on the third scan
        val stable = plan(listOf(child("rec.m4a", size = 60)), grown.nextSnapshot, now = 3000)
        assertEquals(listOf("rec.m4a"), stable.toEnqueue.map { it.name })
    }

    @Test
    fun `processed files are never re-enqueued`() {
        val first = plan(listOf(child("rec.m4a")))
        val second = plan(listOf(child("rec.m4a")), first.nextSnapshot, now = 2000)
        val third = plan(listOf(child("rec.m4a")), second.nextSnapshot, now = 3000)
        assertEquals(emptyList<FolderScanPlanner.Child>(), third.toEnqueue)
        assertEquals(emptyList<FolderScanPlanner.Child>(), third.awaitingStability)
        // the dedup fact survives (stamped by the scan that enqueued it)
        assertEquals(2000L, third.nextSnapshot.single().enqueuedAt)
    }

    @Test
    fun `an enqueued file that later grows stays deduped`() {
        val first = plan(listOf(child("rec.m4a")))
        val second = plan(listOf(child("rec.m4a")), first.nextSnapshot, now = 2000)
        // the file is REWRITTEN in place (size moves) after it was already
        // enqueued once: the dedup fact wins over the stability branch
        val rewritten = plan(listOf(child("rec.m4a", size = 999)), second.nextSnapshot, now = 3000)
        assertEquals(emptyList<FolderScanPlanner.Child>(), rewritten.toEnqueue)
        assertEquals(emptyList<FolderScanPlanner.Child>(), rewritten.awaitingStability)
        assertEquals(2000L, rewritten.nextSnapshot.single().enqueuedAt)
    }

    @Test
    fun `retention never evicts the facts of still-present files`() {
        val children = (1..5).map { child("rec$it.m4a") }
        val first = plan(children)
        val second = plan(children, first.nextSnapshot, now = 2000)
        // all five enqueued; a retention of 2 must NOT evict present files
        val kept = plan(children, second.nextSnapshot, now = 3000, batchCap = 5, processedRetention = 2)
        assertEquals(5, kept.nextSnapshot.size)
        // the cap does bound VANISHED facts (simulate by removing files)
        val shrunk = children.drop(2)
        val third = plan(shrunk, second.nextSnapshot, now = 3000, batchCap = 5, processedRetention = 1)
        assertEquals(3, third.nextSnapshot.size) // 2 present + 1 newest vanished
    }

    @Test
    fun `vanished files drop their unenqueued entries but keep enqueued facts`() {
        val first = plan(listOf(child("a.m4a"), child("b.m4a")))
        val second = plan(listOf(child("a.m4a"), child("b.m4a")), first.nextSnapshot, now = 2000)
        // both stable and enqueued on scan 2
        val third = plan(listOf(child("a.m4a")), second.nextSnapshot, now = 3000)
        // b.m4a vanished AFTER being enqueued: its dedup fact survives
        // (moved-out-and-back must not re-transcribe)...
        assertEquals(setOf("a.m4a", "b.m4a"), third.nextSnapshot.map { it.name }.toSet())
        assertEquals(2000L, third.nextSnapshot.first { it.name == "b.m4a" }.enqueuedAt)
        // ...while an UNENQUEUED vanish (never stable) is forgotten
        val gone = plan(listOf(child("c.m4a")))
        val after = plan(emptyList(), gone.nextSnapshot, now = 2000)
        assertEquals(0, after.nextSnapshot.size)
    }

    @Test
    fun `non-audio files are ignored entirely`() {
        val p = plan(listOf(child("cover.jpg"), child("notes.txt"), child("rec.opus")))
        assertEquals(listOf("rec.opus"), p.awaitingStability.map { it.name })
        assertEquals(listOf("rec.opus"), p.nextSnapshot.map { it.name })
    }

    @Test
    fun `the extension filter is case-insensitive and covers video containers`() {
        assertTrue(FolderScanPlanner.isAudioName("REC.M4A"))
        assertTrue(FolderScanPlanner.isAudioName("clip.MP4"))
        assertFalse(FolderScanPlanner.isAudioName("cover.png"))
        assertFalse(FolderScanPlanner.isAudioName("noext"))
    }

    @Test
    fun `the batch cap defers the tail to the next run`() {
        val children = (1..25).map { child("rec%02d.m4a".format(it)) }
        val first = plan(children)
        val second = plan(children, first.nextSnapshot, now = 2000, batchCap = 10)
        assertEquals(10, second.toEnqueue.size)
        assertTrue(second.morePending)
        // the deferred 15 stay unprocessed and eligible for scan 3
        val third = plan(children, second.nextSnapshot, now = 3000, batchCap = 10)
        assertEquals(10, third.toEnqueue.size)
        assertTrue(third.morePending)
        val fourth = plan(children, third.nextSnapshot, now = 4000, batchCap = 10)
        assertEquals(5, fourth.toEnqueue.size)
        assertFalse(fourth.morePending)
    }

    /**
     * The starvation judgment for the TASK-1130 stable/volatile split,
     * pinned as a conscious decision rather than an accident. A file the
     * worker demoted after a VOLATILE (RAM-derived) duration refusal
     * returns as a seen-unenqueued entry: it stays eligible in LISTING
     * ORDER, so enough of them ahead of the folder can hold the batch
     * cap while pressure persists. Accepted, not fixed, because the
     * retry class is now provably bounded: a STABLE refusal leaves the
     * eligible pool entirely (its never-again stamp), the volatile
     * refusal itself clears when memory recovers (the ceiling rises to
     * the heap-only bound), and a pinned scan's cost per file is one
     * metadata probe, no staging copy. Demoting refused-retry files
     * behind fresh ones would need an attempt marker on [FileSnapshot]
     * (store schema churn) to buy ordering inside a transient window.
     */
    @Test
    fun `a retried file keeps its eligibility slot ahead of the deferred tail`() {
        val children = (1..25).map { child("rec%02d.m4a".format(it)) }
        // Two scans bring every file through the stability wait to
        // eligibility; the cap plans the listing-order head.
        val firstSight = plan(children, emptyList(), now = 1000)
        val eligible = plan(children, firstSight.nextSnapshot, now = 2000)
        assertEquals(20, eligible.toEnqueue.size)

        // The worker demoted those 20 back to enqueuedAt = null (the
        // volatile-refusal retry shape).
        val demoted = eligible.nextSnapshot.map { FileSnapshot(it.name, it.size, null) }

        val reoffered = plan(children, demoted, now = 3000)
        // Same listing order, same batch: the retried head pins the cap
        // and the fresh tail stays deferred.
        assertEquals(20, reoffered.toEnqueue.size)
        assertTrue(reoffered.morePending)
        assertEquals(
            (1..20).map { "rec%02d.m4a".format(it) },
            reoffered.toEnqueue.map { it.name })

        // The deferred tail stays ELIGIBLE (seen-unenqueued), never
        // reset to the stability wait: the starvation is a hold, not a
        // loss, and one clean scan drains it.
        val tailNames = (21..25).map { "rec%02d.m4a".format(it) }.toSet()
        assertEquals(
            List(5) { null },
            reoffered.nextSnapshot.filter { it.name in tailNames }.map { it.enqueuedAt })
        val drained = plan(children, reoffered.nextSnapshot, now = 4000)
        assertEquals(
            (21..25).map { "rec%02d.m4a".format(it) },
            drained.toEnqueue.map { it.name })
        assertFalse(drained.morePending)
    }

    // ---- the backend-scoped refusal stamp (the re-arm rule) ----

    /** The shape the worker's Refused outcome persists: terminal under the
     *  refusing backend, carrying its id. */
    private fun refused(name: String, size: Long = 100, backend: String = "llm") =
        FileSnapshot(name, size, 2000, refusedBy = backend)

    @Test
    fun `a refusal re-enters eligibility after the selected backend flips`() {
        // Refused under the non-streaming backend, file unchanged: the
        // next scan under a DIFFERENT selected backend re-offers it (the
        // refused-files notification's advice, made real).
        val reArmed = plan(
            listOf(child("rec.m4a", size = 42)),
            listOf(refused("rec.m4a", size = 42, backend = "llm")),
            now = 3000, selectedBackendId = "streaming")
        assertEquals(listOf("rec.m4a"), reArmed.toEnqueue.map { it.name })
        // The re-armed enqueue is a NORMAL stamp: unscoped, never again.
        assertEquals(3000L, reArmed.nextSnapshot.single().enqueuedAt)
        assertEquals(null, reArmed.nextSnapshot.single().refusedBy)
    }

    @Test
    fun `a refusal stays settled while the same backend stays selected`() {
        val settled = plan(
            listOf(child("rec.m4a", size = 42)),
            listOf(refused("rec.m4a", size = 42, backend = "llm")),
            now = 3000, selectedBackendId = "llm")
        assertEquals(emptyList<FolderScanPlanner.Child>(), settled.toEnqueue)
        assertEquals(emptyList<FolderScanPlanner.Child>(), settled.awaitingStability)
        // The refusal fact survives verbatim (stamp and scoping backend).
        assertEquals(refused("rec.m4a", size = 42), settled.nextSnapshot.single())
    }

    @Test
    fun `a re-armed refusal that grew waits against the new size`() {
        // The size moved since the refusal: the stability wait guards the
        // re-offer like any second sight (no enqueue off a stale baseline).
        val grown = plan(
            listOf(child("rec.m4a", size = 60)),
            listOf(refused("rec.m4a", size = 42, backend = "llm")),
            now = 3000, selectedBackendId = "streaming")
        assertEquals(emptyList<FolderScanPlanner.Child>(), grown.toEnqueue)
        assertEquals(listOf("rec.m4a"), grown.awaitingStability.map { it.name })
        assertEquals(60L, grown.nextSnapshot.single().size)
    }

    @Test
    fun `a blank selected backend keeps refusals settled`() {
        // No backend configured: re-offering would only cycle the
        // copy-and-fail churn, so the conservative shape holds the stamp.
        val settled = plan(
            listOf(child("rec.m4a", size = 42)),
            listOf(refused("rec.m4a", size = 42, backend = "llm")),
            now = 3000, selectedBackendId = null)
        assertEquals(emptyList<FolderScanPlanner.Child>(), settled.toEnqueue)
        assertEquals(2000L, settled.nextSnapshot.single().enqueuedAt)
    }

    @Test
    fun `a vanished refusal keeps its scoped fact for the move-back`() {
        // The file is gone from the listing: like any enqueued-class fact
        // the refusal survives (if the user switches BACK before the file
        // returns, it is still settled under the old backend).
        val kept = plan(
            emptyList(),
            listOf(refused("rec.m4a", size = 42, backend = "llm")),
            now = 3000, selectedBackendId = "streaming")
        assertEquals(refused("rec.m4a", size = 42), kept.nextSnapshot.single())
    }

    // ---- the llm row's model-scoped refusal stamp ----

    /** The llm refusal shape the worker persists when its verdict keyed on
     *  a selected model (the only row where it can). */
    private fun refusedLlm(name: String, size: Long = 42, model: String = "/models/gemma.litertlm") =
        FileSnapshot(name, size, 2000, refusedBy = "llm", refusedByModel = model)

    @Test
    fun `an llm refusal stays settled while the same model stays selected`() {
        val settled = plan(
            listOf(child("rec.m4a", size = 42)),
            listOf(refusedLlm("rec.m4a")),
            now = 3000, selectedBackendId = "llm",
            selectedModelPath = "/models/gemma.litertlm")
        assertEquals(emptyList<FolderScanPlanner.Child>(), settled.toEnqueue)
        assertEquals(refusedLlm("rec.m4a"), settled.nextSnapshot.single())
    }

    @Test
    fun `a model-only flip inside the llm backend re-arms its refusals`() {
        // The llm row's verdict keys on the SELECTED model
        // (requiresVadAlignedChunkingFor): Gemma forces whole-file, a
        // VibeVoice-named import rides the streaming loop, so the same
        // backend id under a different model is a DIFFERENT verdict and
        // the refused file must be re-offered (the id-only key kept it
        // settled forever).
        val reArmed = plan(
            listOf(child("rec.m4a", size = 42)),
            listOf(refusedLlm("rec.m4a", model = "/models/gemma.litertlm")),
            now = 3000, selectedBackendId = "llm",
            selectedModelPath = "/models/vibegoice.litertlm")
        assertEquals(listOf("rec.m4a"), reArmed.toEnqueue.map { it.name })
        // The re-armed enqueue is a NORMAL stamp: unscoped, never again.
        assertEquals(3000L, reArmed.nextSnapshot.single().enqueuedAt)
        assertEquals(null, reArmed.nextSnapshot.single().refusedBy)
        assertEquals(null, reArmed.nextSnapshot.single().refusedByModel)
    }

    @Test
    fun `a model-independent stamp settles under any selected model`() {
        // The FileTooLarge stamp's shape: the byte bound ignores the model,
        // so the stamp carries NO model key even under the llm row (whose
        // duration verdict does). Value equality against the selection's
        // non-null model re-armed such a stamp on EVERY scan with no flip
        // anywhere (re-copy, re-refuse, summary re-post, forever): a null
        // stamp model means model-INDEPENDENT, so it settles under any.
        val settled = plan(
            listOf(child("rec.m4a", size = 42)),
            listOf(FileSnapshot("rec.m4a", 42, 2000, refusedBy = "llm")),
            now = 3000, selectedBackendId = "llm",
            selectedModelPath = "/models/gemma-4.litertlm")
        assertEquals(emptyList<FolderScanPlanner.Child>(), settled.toEnqueue)
        assertEquals(emptyList<FolderScanPlanner.Child>(), settled.awaitingStability)
        assertEquals(FileSnapshot("rec.m4a", 42, 2000, refusedBy = "llm"),
            settled.nextSnapshot.single())
    }

    @Test
    fun `a model-keyed stamp re-arms under a null selection model`() {
        // A model-keyed llm stamp re-arms when the selection carries no
        // model key (the verdict falls back to the resident engine and
        // must not be trusted as the same one)...
        val noModel = plan(
            listOf(child("rec.m4a", size = 42)),
            listOf(refusedLlm("rec.m4a")),
            now = 3000, selectedBackendId = "llm", selectedModelPath = null)
        assertEquals(listOf("rec.m4a"), noModel.toEnqueue.map { it.name })
        // ...and an id-shaped stamp (every non-llm row, refusedByModel
        // null) stays settled under its own id, because its verdict never
        // read the model (a null stamp model settles under ANY selection
        // model; the pinned test above is the selection-null half).
        val idShaped = plan(
            listOf(child("rec.m4a", size = 42)),
            listOf(refused("rec.m4a", backend = "parakeet")),
            now = 3000, selectedBackendId = "parakeet",
            selectedModelPath = null)
        assertEquals(emptyList<FolderScanPlanner.Child>(), idShaped.toEnqueue)
        assertEquals(emptyList<FolderScanPlanner.Child>(), idShaped.awaitingStability)
    }

}
