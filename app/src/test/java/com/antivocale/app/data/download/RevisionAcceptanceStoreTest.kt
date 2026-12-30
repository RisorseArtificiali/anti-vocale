package com.antivocale.app.data.download

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * TASK-1226 slice 3 (AC#4, ACCETTARE): the persisted acceptance baseline of
 * a user-accepted upstream revision - the MTP .version-marker lesson the
 * slice-2 review demanded before any update surface could ship. The store
 * is the ADDITIVE third arm of the load gates' acceptance composition
 * (current pin, shipped history, accepted revision), so its semantics the
 * tests pin here are the ones NON ROMPERE rests on:
 *
 * - a file's accepted shas form a LIST: recording a second revision must
 *   never evict the sha the disk still holds (a single-value map would
 *   reject a working install the moment the user accepts a SECOND update,
 *   re-opening the byte-drift class mid-update);
 * - the exact-row removal (P3) removes only the (file, sha) a failed or
 *   cancelled update wrote at tap, leaving older accepted rows intact;
 * - the recovery prune keeps only rows whose sha matches the live bytes;
 * - persistence is the tmp+rename JSON with a corrupt-file degradation to
 *   empty (the PinHeals contract).
 */
class RevisionAcceptanceStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun reset() {
        RevisionAcceptanceStore.resetForTest(tmp.newFolder())
    }

    @Test
    fun `record then read round-trips through a fresh init`() {
        val filesDir = tmp.newFolder()
        RevisionAcceptanceStore.resetForTest(filesDir)
        RevisionAcceptanceStore.record("dir", "f.onnx", "a".repeat(64))
        assertEquals(listOf("a".repeat(64)), RevisionAcceptanceStore.accepted("dir", "f.onnx"))
        assertTrue(RevisionAcceptanceStore.accepted("dir", "other.onnx").isEmpty())
        assertTrue(RevisionAcceptanceStore.accepted("otherdir", "f.onnx").isEmpty())

        // The row persisted as JSON under the store's own file name.
        assertTrue(File(filesDir, "revision-acceptance.json").isFile)
    }

    @Test
    fun `recording a second revision keeps the first - the list never evicts the sha the disk may hold`() {
        reset()
        RevisionAcceptanceStore.record("dir", "f.onnx", "a".repeat(64))
        RevisionAcceptanceStore.record("dir", "f.onnx", "b".repeat(64))

        assertEquals(
            listOf("a".repeat(64), "b".repeat(64)),
            RevisionAcceptanceStore.accepted("dir", "f.onnx"))

        // Re-recording the same sha is a no-op (dedup, order preserved).
        RevisionAcceptanceStore.record("dir", "f.onnx", "b".repeat(64))
        assertEquals(
            listOf("a".repeat(64), "b".repeat(64)),
            RevisionAcceptanceStore.accepted("dir", "f.onnx"))
    }

    @Test
    fun `the exact-row removal drops only the sha a failed update wrote`() {
        reset()
        RevisionAcceptanceStore.record("dir", "f.onnx", "a".repeat(64))
        RevisionAcceptanceStore.record("dir", "f.onnx", "b".repeat(64))
        RevisionAcceptanceStore.record("dir", "g.onnx", "c".repeat(64))

        RevisionAcceptanceStore.remove("dir", "f.onnx", "b".repeat(64))

        assertEquals(listOf("a".repeat(64)), RevisionAcceptanceStore.accepted("dir", "f.onnx"))
        assertEquals(listOf("c".repeat(64)), RevisionAcceptanceStore.accepted("dir", "g.onnx"))
        // Removing a sha that is not recorded changes nothing.
        RevisionAcceptanceStore.remove("dir", "f.onnx", "z".repeat(64))
        assertEquals(listOf("a".repeat(64)), RevisionAcceptanceStore.accepted("dir", "f.onnx"))
    }

    @Test
    fun `acceptedFor exposes the whole dir and survives the disk round-trip`() {
        val filesDir = tmp.newFolder()
        RevisionAcceptanceStore.resetForTest(filesDir)
        RevisionAcceptanceStore.record("dir", "f.onnx", "a".repeat(64))
        RevisionAcceptanceStore.record("dir", "g.onnx", "b".repeat(64))

        // Round-trip: wipe the in-memory state only by re-initializing over
        // the same filesDir (init is idempotent-skip, so force via reset at
        // the SAME root).
        RevisionAcceptanceStore.resetForTest(filesDir)

        assertEquals(
            mapOf(
                "f.onnx" to listOf("a".repeat(64)),
                "g.onnx" to listOf("b".repeat(64))),
            RevisionAcceptanceStore.acceptedFor("dir"))
    }

    @Test
    fun `the recovery prune keeps only rows matching the live bytes`() {
        val filesDir = tmp.newFolder()
        RevisionAcceptanceStore.resetForTest(filesDir)
        val live = tmp.newFolder()
        val bytes = ByteArray(2048).also { it[0] = 0x08 }
        val liveSha = HashVerifier.sha256(File(live, "f.onnx").apply { writeBytes(bytes) })
        File(live, "g.onnx").writeBytes(ByteArray(2048).also { it[0] = 0x08 })

        RevisionAcceptanceStore.record("dir", "f.onnx", liveSha)       // matches the disk
        RevisionAcceptanceStore.record("dir", "f.onnx", "z".repeat(64)) // a failed update's row
        RevisionAcceptanceStore.record("dir", "g.onnx", "y".repeat(64)) // file drifted too: stale

        RevisionAcceptanceStore.retainMatching("dir", live)

        assertEquals(listOf(liveSha), RevisionAcceptanceStore.accepted("dir", "f.onnx"))
        assertTrue(RevisionAcceptanceStore.accepted("dir", "g.onnx").isEmpty())
    }

    @Test
    fun `a corrupt store file degrades to empty instead of throwing`() {
        val filesDir = tmp.newFolder()
        File(filesDir, "revision-acceptance.json").writeText("{ not json")
        RevisionAcceptanceStore.resetForTest(filesDir)

        assertTrue(RevisionAcceptanceStore.acceptedFor("dir").isEmpty())
        // Recording still works (rewrites the file wholesale).
        RevisionAcceptanceStore.record("dir", "f.onnx", "a".repeat(64))
        assertEquals(listOf("a".repeat(64)), RevisionAcceptanceStore.accepted("dir", "f.onnx"))
    }

    @Test
    fun `the persisted JSON is written tmp-then-rename so a crash never truncates the live file`() {
        val filesDir = tmp.newFolder()
        RevisionAcceptanceStore.resetForTest(filesDir)
        RevisionAcceptanceStore.record("dir", "f.onnx", "a".repeat(64))

        val store = File(filesDir, "revision-acceptance.json")
        assertTrue(store.isFile)
        // No leftover tmp sibling after the write.
        assertTrue(Files.list(filesDir.toPath()).use { s ->
            s.noneMatch { it.fileName.toString().endsWith(".tmp") } })
    }

    /**
     * TASK-1361 AC#2/#3/#5/#6: a refused rename must leave the live file
     * byte-identical (never the torn in-place rewrite), report the failure
     * to the caller, keep the in-memory map ahead, and leave the leftover
     * tmp inert at the next init (read from the store, never the tmp).
     *
     * The rename is forced to fail through the directory write bit: seeding
     * the tmp sibling first lets persist truncate it (truncating an
     * existing file needs no directory write), while renaming, creating or
     * deleting entries in a read-only directory fails. The forcing relies
     * on POSIX owner-permission enforcement, so it holds under the local
     * and CI runners (non-root JVMs) but would not under a root JVM.
     */
    @Test
    fun `a refused rename never rewrites the live store in place`() {
        val filesDir = tmp.newFolder()
        RevisionAcceptanceStore.resetForTest(filesDir)
        assertTrue(RevisionAcceptanceStore.record("dir", "f.onnx", "a".repeat(64)))
        val store = File(filesDir, "revision-acceptance.json")
        val before = store.readBytes()

        File(filesDir, "revision-acceptance.json.tmp").writeText("")
        filesDir.setWritable(false)
        try {
            assertFalse(RevisionAcceptanceStore.record("dir", "f.onnx", "b".repeat(64)))
        } finally {
            filesDir.setWritable(true)
        }

        // The live file was never opened for writing.
        assertTrue(store.readBytes().contentEquals(before))
        // The in-memory map stays ahead: this process still sees both rows.
        assertEquals(
            listOf("a".repeat(64), "b".repeat(64)),
            RevisionAcceptanceStore.accepted("dir", "f.onnx"))

        // The refused write left the tmp behind (the read-only directory
        // blocks even the best-effort delete); a re-init reads the live
        // file, not the tmp, so only the row that landed survives.
        RevisionAcceptanceStore.resetForTest(filesDir)
        assertEquals(listOf("a".repeat(64)), RevisionAcceptanceStore.accepted("dir", "f.onnx"))
        assertTrue(File(filesDir, "revision-acceptance.json.tmp").isFile)
    }

    /** TASK-1361 AC#6: every mutating arm carries the write outcome. */
    @Test
    fun `the write outcome is caller-visible on every mutating arm`() {
        val filesDir = tmp.newFolder()
        RevisionAcceptanceStore.resetForTest(filesDir)
        assertTrue(RevisionAcceptanceStore.record("dir", "f.onnx", "a".repeat(64)))
        assertTrue(RevisionAcceptanceStore.remove("dir", "f.onnx", "a".repeat(64)))
        assertTrue(RevisionAcceptanceStore.remove("dir", "f.onnx", "z".repeat(64)))
        assertTrue(RevisionAcceptanceStore.record("dir2", "g.onnx", "b".repeat(64)))
        assertTrue(RevisionAcceptanceStore.removeAllFor("dir2"))
        assertTrue(RevisionAcceptanceStore.removeAllFor("never-recorded"))

        val live = tmp.newFolder()
        val f = File(live, "h.onnx").apply { writeBytes(ByteArray(16)) }
        assertTrue(RevisionAcceptanceStore.record("dir3", "h.onnx", HashVerifier.sha256(f)))
        assertTrue(RevisionAcceptanceStore.retainMatching("dir3", live))
    }
}
