package com.antivocale.app.data.download

import com.antivocale.app.transcription.sha256ForTest
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * TASK-1351 (coordinator condition b): one JVM test per on-disk state the
 * move-then-swap update can leave behind, each built on real temp
 * directories, asserting the post-sweep DIRECTORY state and the acceptance
 * rows. The states, in the task's design vocabulary (S = staging twin, O =
 * old twin, L = live):
 *
 * - S1: S + complete L, no O (kill in build/verify, or between verify and
 *   the first move): the live never stopped being usable; the sweep deletes
 *   the staging and prunes the rows whose sha matches no live byte.
 * - S2: S + PARTIAL L, no O (kill during the c1 moves): the sweep moves the
 *   already-moved unchanged files BACK into the live dir (the R2 restore),
 *   so the live converges to the complete OLD revision, never a
 *   complete-mixed chimera.
 * - S3: S + O, L absent (kill between the two directory renames): the old
 *   bytes become the live dir again (R1); the staging's files all have
 *   homonyms in the restored live (R2 no-op); rows pruned to the old bytes.
 * - S4: O + complete L, no S (kill after the swap with the cleanup dead):
 *   the old twin goes, the live bytes and their rows stay.
 * - S5: clean tree: no-op.
 * - Residual: S + L absent, no O (another lane removed the partial live
 *   before the sweep): the sweep closes the state WITHOUT resurrecting
 *   anything - staging deleted, every row of the dir pruned.
 * - PUNTO 2's manifest arms: a manifest-listed drifted file with no live
 *   homonym is NEVER restored (the live stays the pure old revision); a
 *   staging WITHOUT a manifest restores nothing (no moved file can exist);
 *   a TRUNCATED manifest fails closed leaving the twins; a STRAY manifest
 *   in the new live is removed with the S4 old twin.
 *
 * Byte legend: [oldEncoder]/[stableBytes] are the OLD revision,
 * [newEncoder] is the revision the update was landing. The drifted file is
 * the encoder; everything else (decoder, its sidecar, the supplement) is
 * unchanged content that c1 moves by rename.
 */
class RevisionUpdateRecoveryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var storage: File
    private lateinit var filesDir: File

    private val encoder = "encoder.int8.onnx"
    private val decoder = "decoder.int8.onnx"
    private val supplement = "supplement.vocab"

    private fun onnx(marker: Byte): ByteArray = ByteArray(2048).also { it[0] = 0x08; it[100] = marker }
    private val oldEncoder = onnx(0x22)
    private val newEncoder = onnx(0x11)
    private val stableBytes = onnx(0x33)

    @Before
    fun setUp() {
        filesDir = tmp.newFolder("files")
        storage = tmp.newFolder("storage")
        RevisionAcceptanceStore.resetForTest(filesDir)
    }

    private fun dir(name: String, vararg files: Pair<String, ByteArray>): File =
        File(storage, name).apply {
            mkdirs()
            files.forEach { (n, b) ->
                File(this, n).writeBytes(b)
                File(this, "$n.size").writeText(b.size.toString())
            }
        }

    /** The complete OLD revision exactly as it looks before any update. */
    private fun oldRevisionFiles(): Array<Pair<String, ByteArray>> = arrayOf(
        encoder to oldEncoder,
        decoder to stableBytes,
    )

    /** Every post-download staging carries its manifest (the runner's own writer). */
    private fun withManifest(staging: File, vararg drifted: String): File {
        RevisionUpdateManifest.write(staging, drifted.toSet())
        return staging
    }

    private fun rows(): Map<String, List<String>> = RevisionAcceptanceStore.acceptedFor("model-v1")

    @Test
    fun `S1 staging beside a complete live is deleted and the stale rows pruned`() {
        dir("model-v1", *oldRevisionFiles())
        File(storage, "model-v1/$supplement").writeText("vocab")
        // The staging holds ONLY the downloaded drifted file: the kill
        // landed in the build phase, before any move.
        withManifest(dir("model-v1-update", encoder to newEncoder), encoder)
        // The tap wrote the new sha; an older acceptance describes the old bytes.
        RevisionAcceptanceStore.record("model-v1", encoder, sha256ForTest(newEncoder))
        RevisionAcceptanceStore.record("model-v1", encoder, sha256ForTest(oldEncoder))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertEquals(sha256ForTest(oldEncoder), HashVerifier.sha256(File(storage, "model-v1/$encoder")))
        assertEquals(sha256ForTest(stableBytes), HashVerifier.sha256(File(storage, "model-v1/$decoder")))
        assertEquals("vocab", File(storage, "model-v1/$supplement").readText())
        assertFalse(File(storage, "model-v1-update").exists())
        assertFalse(File(storage, "model-v1-old").exists())
        assertEquals(mapOf(encoder to listOf(sha256ForTest(oldEncoder))), rows())
    }

    @Test
    fun `S2 a partial live gets its moved files restored to the complete old revision`() {
        // The kill landed mid-c1: the decoder and its sidecar were already
        // MOVED into the staging, the encoder (drifted) and its sidecar
        // stayed in the live dir, the supplement moved with the rest.
        dir("model-v1", encoder to oldEncoder)
        withManifest(dir("model-v1-update",
            encoder to newEncoder,
            decoder to stableBytes), encoder)
        File(storage, "model-v1-update/$supplement").writeText("vocab")
        RevisionAcceptanceStore.record("model-v1", encoder, sha256ForTest(newEncoder))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        // The live dir converged to the complete OLD revision: the moved
        // files came back by rename, the drifted file kept its old bytes.
        assertEquals(sha256ForTest(oldEncoder), HashVerifier.sha256(File(storage, "model-v1/$encoder")))
        assertEquals(sha256ForTest(stableBytes), HashVerifier.sha256(File(storage, "model-v1/$decoder")))
        assertEquals("vocab", File(storage, "model-v1/$supplement").readText())
        // The sidecars rode along with their files (the move set and the
        // restore set both treat them as ordinary files).
        assertTrue(File(storage, "model-v1/$encoder.size").isFile)
        assertTrue(File(storage, "model-v1/$decoder.size").isFile)
        assertFalse(File(storage, "model-v1-update").exists())
        assertFalse(File(storage, "model-v1-old").exists())
        assertTrue("the stale row must be pruned", rows().isEmpty())
    }

    @Test
    fun `S3 old twin with no live is restored and the staging closed without mixing`() {
        // Kill between the two directory renames: the old dir holds the old
        // drifted bytes, the staging is the COMPLETE new revision (the c1
        // moves finished before the kill).
        dir("model-v1-old", encoder to oldEncoder)
        withManifest(dir("model-v1-update",
            encoder to newEncoder,
            decoder to stableBytes), encoder)
        File(storage, "model-v1-update/$supplement").writeText("vocab")
        RevisionAcceptanceStore.record("model-v1", encoder, sha256ForTest(newEncoder))
        RevisionAcceptanceStore.record("model-v1", encoder, sha256ForTest(oldEncoder))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        // The old bytes are the live revision again, complete.
        assertEquals(sha256ForTest(oldEncoder), HashVerifier.sha256(File(storage, "model-v1/$encoder")))
        assertEquals(sha256ForTest(stableBytes), HashVerifier.sha256(File(storage, "model-v1/$decoder")))
        assertEquals("vocab", File(storage, "model-v1/$supplement").readText())
        assertFalse(File(storage, "model-v1-old").exists())
        assertFalse(File(storage, "model-v1-update").exists())
        assertEquals(mapOf(encoder to listOf(sha256ForTest(oldEncoder))), rows())
    }

    @Test
    fun `S4 old twin beside a completed live is deleted and the records kept`() {
        dir("model-v1", encoder to newEncoder, decoder to stableBytes)
        dir("model-v1-old", encoder to oldEncoder)
        RevisionAcceptanceStore.record("model-v1", encoder, sha256ForTest(newEncoder))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertEquals(sha256ForTest(newEncoder), HashVerifier.sha256(File(storage, "model-v1/$encoder")))
        assertFalse(File(storage, "model-v1-old").exists())
        assertFalse(File(storage, "model-v1-update").exists())
        assertEquals(mapOf(encoder to listOf(sha256ForTest(newEncoder))), rows())
    }

    @Test
    fun `S5 a healthy tree is a no-op`() {
        dir("model-v1", *oldRevisionFiles())
        RevisionAcceptanceStore.record("model-v1", encoder, sha256ForTest(oldEncoder))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertEquals(sha256ForTest(oldEncoder), HashVerifier.sha256(File(storage, "model-v1/$encoder")))
        assertFalse(File(storage, "model-v1-old").exists())
        assertFalse(File(storage, "model-v1-update").exists())
        assertEquals(mapOf(encoder to listOf(sha256ForTest(oldEncoder))), rows())
    }

    @Test
    fun `residual - staging with no live and no old closes without resurrecting anything`() {
        withManifest(dir("model-v1-update",
            encoder to newEncoder,
            decoder to stableBytes), encoder)
        RevisionAcceptanceStore.record("model-v1", encoder, sha256ForTest(newEncoder))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertFalse(File(storage, "model-v1").exists())
        assertFalse(File(storage, "model-v1-update").exists())
        assertFalse(File(storage, "model-v1-old").exists())
        assertTrue("every row must go - no byte on disk matches them", rows().isEmpty())
    }

    @Test
    fun `S3 with a download-only staging restores the old dir and prunes the rows`() {
        // The corner the minimal fixtures pin: a staging that never got
        // past the download phase (kill during build), found in the S3
        // shape because the live had already been renamed away.
        dir("model-v1-old", encoder to oldEncoder, decoder to stableBytes)
        withManifest(dir("model-v1-update", encoder to newEncoder), encoder)
        RevisionAcceptanceStore.record("model-v1", encoder, sha256ForTest(newEncoder))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertEquals(sha256ForTest(oldEncoder), HashVerifier.sha256(File(storage, "model-v1/$encoder")))
        assertEquals(sha256ForTest(stableBytes), HashVerifier.sha256(File(storage, "model-v1/$decoder")))
        assertFalse(File(storage, "model-v1-old").exists())
        assertFalse(File(storage, "model-v1-update").exists())
        assertTrue(RevisionAcceptanceStore.acceptedFor("model-v1").isEmpty())
    }

    @Test
    fun `the sweep is idempotent - a second run over any leftover state converges`() {
        // S2-shaped leftover, swept twice: the second pass must find a
        // healthy tree and change nothing (every recovery step is
        // conditional on what the disk shows).
        dir("model-v1", encoder to oldEncoder)
        withManifest(dir("model-v1-update",
            encoder to newEncoder,
            decoder to stableBytes), encoder)
        RevisionAcceptanceStore.record("model-v1", encoder, sha256ForTest(newEncoder))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))
        val afterFirst = HashVerifier.sha256(File(storage, "model-v1/$encoder"))
        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertEquals(afterFirst, HashVerifier.sha256(File(storage, "model-v1/$encoder")))
        assertFalse(File(storage, "model-v1-update").exists())
        assertFalse(File(storage, "model-v1-old").exists())
    }

    /**
     * Coordinator round 2, PUNTO 2: a drifted file with NO live homonym
     * (added upstream) is listed in the staging's manifest, so the sweep's
     * restore NEVER moves it back: the live dir converges to the complete
     * OLD revision WITHOUT the new-revision file (never complete-mixed),
     * and the file itself dies with the staging (re-downloaded at the next
     * tap).
     */
    @Test
    fun `a manifest-listed added file is never restored - the live stays pure old`() {
        val added = "new-upstream.onnx"
        // Partial live: the encoder (drifted, old bytes) stayed; the decoder
        // was already moved into the staging.
        dir("model-v1", encoder to oldEncoder)
        withManifest(dir("model-v1-update",
            encoder to newEncoder,
            decoder to stableBytes,
            added to newEncoder), encoder, added)
        RevisionAcceptanceStore.record("model-v1", encoder, sha256ForTest(newEncoder))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertEquals(sha256ForTest(oldEncoder), HashVerifier.sha256(File(storage, "model-v1/$encoder")))
        assertEquals(sha256ForTest(stableBytes), HashVerifier.sha256(File(storage, "model-v1/$decoder")))
        assertFalse("the added file must not leak into the live dir",
            File(storage, "model-v1/$added").exists())
        assertFalse(File(storage, "model-v1-update").exists())
        assertFalse(File(storage, "model-v1-old").exists())
        assertTrue("the stale row must be pruned", rows().isEmpty())
    }

    /**
     * PUNTO 2's invariant: a staging WITHOUT a manifest cannot contain a
     * moved file (the manifest is born before the first downloaded byte,
     * long before c1), so the sweep deletes it and restores NOTHING - the
     * live dir is left exactly as found.
     */
    @Test
    fun `an empty staging without a manifest is deleted and restores nothing`() {
        dir("model-v1", encoder to oldEncoder)
        // The dispatch-time shape: the tap mkdirs the staging before the
        // runner ever writes its manifest. No file, nothing to restore.
        File(storage, "model-v1-update").mkdirs()

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertEquals(sha256ForTest(oldEncoder), HashVerifier.sha256(File(storage, "model-v1/$encoder")))
        assertFalse(File(storage, "model-v1-update").exists())
        assertFalse(File(storage, "model-v1-old").exists())
    }

    /**
     * Code-review round 2, finding 3: interim build 9e398541 moved files
     * with NO manifest, so a manifest-less staging holding files the live
     * dir lacks is the SUSPECT shape. The sweep fails closed on it: the
     * twins stay on disk (they may be the only copies of moved files) and
     * nothing is restored - the state re-presents to the next sweep or
     * heals through a re-download.
     */
    @Test
    fun `a manifest-less staging holding files the live lacks fails closed`() {
        dir("model-v1", encoder to oldEncoder)
        val staging = dir("model-v1-update", decoder to stableBytes)

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertEquals(sha256ForTest(oldEncoder), HashVerifier.sha256(File(storage, "model-v1/$encoder")))
        assertFalse("nothing may be restored without a manifest",
            File(storage, "model-v1/$decoder").exists())
        assertTrue("the suspect staging must survive the fail-closed sweep",
            staging.isDirectory)
    }

    /**
     * PUNTO 2's fail-closed arm: an UNREADABLE or truncated manifest means
     * the sweep cannot know which staging files are downloads: it leaves
     * BOTH twins on disk and moves nothing (no guessing).
     */
    @Test
    fun `a truncated manifest fails closed - the twins stay and nothing moves`() {
        dir("model-v1", encoder to oldEncoder)
        val staging = dir("model-v1-update",
            encoder to newEncoder,
            decoder to stableBytes)
        // A manifest missing its END sentinel: truncated.
        File(staging, RevisionUpdateManifest.FILE_NAME).writeText("v1 2\nencoder.int8.onnx\nencoder.int8.onn")

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertEquals(sha256ForTest(oldEncoder), HashVerifier.sha256(File(storage, "model-v1/$encoder")))
        assertFalse("nothing may be restored off a truncated manifest",
            File(storage, "model-v1/$decoder").exists())
        assertTrue("the staging twin must survive the fail-closed sweep", staging.isDirectory)
    }

    /**
     * TASK-1355 (AC#4): a manifest truncated by a crash during its OWN
     * write. The runner writes it fsynced BEFORE the first downloaded
     * byte and reads it back never, so a staging holding NOTHING but the
     * broken manifest is exactly that crash: no download, no c1 move,
     * the live dir was never touched. Left alone (the pre-1355
     * fail-closed posture) the state re-presents to every sweep and
     * every lane forever: the update refuses, the re-download fails
     * closed, only a delete escapes it. The self-heal discards the
     * staging (it holds nothing the live dir could ever need) and the
     * tree settles; the rows describing the untouched live bytes stay.
     */
    @Test
    fun `a truncated manifest alone in the staging self-heals - the crashed write is discarded`() {
        dir("model-v1", *oldRevisionFiles())
        val staging = File(storage, "model-v1-update").apply { mkdirs() }
        // A manifest missing its END sentinel: truncated mid-write, and
        // the ONLY file the crash left behind.
        File(staging, RevisionUpdateManifest.FILE_NAME).writeText("v1 1\nencoder.int8.onn")
        RevisionAcceptanceStore.record("model-v1", encoder, sha256ForTest(oldEncoder))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertEquals(sha256ForTest(oldEncoder), HashVerifier.sha256(File(storage, "model-v1/$encoder")))
        assertEquals(sha256ForTest(stableBytes), HashVerifier.sha256(File(storage, "model-v1/$decoder")))
        assertFalse("the crashed write's staging is discarded", staging.exists())
        assertFalse(File(storage, "model-v1-old").exists())
        assertEquals(mapOf(encoder to listOf(sha256ForTest(oldEncoder))), rows())
    }

    /**
     * TASK-1355 (AC#4): the same self-heal through the WRITE lane's
     * pre-flight, the arm that un-bricks the variant's re-download (the
     * lane the permanent fail-closed wedged hardest).
     */
    @Test
    fun `settle answers true over a crashed manifest write`() {
        dir("model-v1", *oldRevisionFiles())
        val staging = File(storage, "model-v1-update").apply { mkdirs() }
        File(staging, RevisionUpdateManifest.FILE_NAME).writeText("v1 1")

        assertTrue(RevisionUpdateRecovery.settle(File(storage, "model-v1")))

        assertFalse(staging.exists())
        assertTrue(File(storage, "model-v1/$encoder").isFile)
    }

    /**
     * PUNTO 2's stray rule: a kill between c3 and the manifest's removal
     * leaves the reserved file inside the NEW live (an S4 state): the sweep
     * deletes the old twin AND removes the stray, so no reserved file
     * outlives its update.
     */
    @Test
    fun `a stray manifest in the new live is removed with the old twin`() {
        val live = dir("model-v1", encoder to newEncoder, decoder to stableBytes)
        RevisionUpdateManifest.write(live, emptySet())
        dir("model-v1-old", encoder to oldEncoder)
        RevisionAcceptanceStore.record("model-v1", encoder, sha256ForTest(newEncoder))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertEquals(sha256ForTest(newEncoder), HashVerifier.sha256(File(storage, "model-v1/$encoder")))
        assertFalse(File(storage, "model-v1-old").exists())
        assertFalse("the stray manifest must not outlive its update",
            File(live, RevisionUpdateManifest.FILE_NAME).exists())
        assertEquals(mapOf(encoder to listOf(sha256ForTest(newEncoder))), rows())
    }

    @Test
    fun `the orphan-cleaner guard names the staging and old twins of every valid dir`() {
        assertEquals(
            setOf("a", "a-update", "a-old", "b", "b-update", "b-old"),
            UpdateDirNames.guarded(setOf("a", "b")))
    }
}
