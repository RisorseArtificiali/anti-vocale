package com.antivocale.app.transcription

import com.antivocale.app.data.catalog.CatalogFile
import com.antivocale.app.data.catalog.CatalogPin
import com.antivocale.app.data.catalog.CatalogVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * TASK-479 / GH #88: the content layer of load-time model validation. The
 * vitals crash was a length-complete but content-corrupt encoder whose bytes
 * reached the native loader and aborted the process; these tests pin that the
 * same condition is now caught before any native call. The heal is the
 * orchestrator's directory delete (catalog models only); nothing here
 * exercises a heal.
 */
class ModelDirIntegrityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A valid 2KB ONNX-looking file: 0x08 first byte, over the floor. */
    private fun writeOnnx(dir: File, name: String, bytes: ByteArray = onnxBytes()): File =
        File(dir, name).apply { writeBytes(bytes) }

    private fun onnxBytes(): ByteArray =
        ByteArray(2048).also { it[0] = 0x08 }

    private fun variant(vararg files: CatalogFile) = CatalogVariant(
        name = "test", dirName = "test", estimatedSizeMB = 1,
        source = com.antivocale.app.data.catalog.CatalogSource(kind = "huggingface", repo = "org/x"),
        files = files.toList(),
    )

    /** Same length, valid header, different bytes: only the hash catches it. */
    private fun corrupt(b: ByteArray): ByteArray =
        b.clone().also { it[1000] = (it[1000] + 1).toByte() }

    @Test
    fun `healthy dir with matching pin passes`() {
        val dir = tmp.newFolder()
        val bytes = onnxBytes()
        val file = writeOnnx(dir, "encoder.int8.onnx", bytes)
        File(dir, "encoder.int8.onnx.size").writeText(bytes.size.toString())

        val failures = ModelDirIntegrity.verify(dir, variant(
            CatalogFile("encoder.int8.onnx", sha256 = sha256ForTest(bytes))))

        assertTrue("expected no failures, got $failures", failures.isEmpty())
    }

    @Test
    fun `length-complete but corrupt content fails the pin`() {
        val dir = tmp.newFolder()
        val goodBytes = onnxBytes()
        val file = writeOnnx(dir, "encoder.int8.onnx", goodBytes)
        // Same length, valid header, different bytes: only the hash catches it.
        val corruptBytes = corrupt(goodBytes)
        file.writeBytes(corruptBytes)
        File(dir, "encoder.int8.onnx.size").writeText(goodBytes.size.toString())

        val failures = ModelDirIntegrity.verify(dir, variant(
            CatalogFile("encoder.int8.onnx", sha256 = sha256ForTest(goodBytes))))

        assertEquals(listOf("encoder.int8.onnx"), failures.map { it.file.name })
        assertTrue(failures.single().reason.contains("SHA-256"))
    }

    @Test
    fun `structural corruption fails even without pins`() {
        val dir = tmp.newFolder()
        // Valid first byte but under the ONNX floor: a stub, not a graph.
        File(dir, "decoder.int8.onnx").apply {
            writeBytes(ByteArray(512).also { it[0] = 0x08 })
        }

        val failures = ModelDirIntegrity.verify(dir, variant(CatalogFile("decoder.int8.onnx")))

        assertEquals(1, failures.size)
        assertTrue(failures.single().reason.contains("truncated"))
    }

    @Test
    fun `unpinned content corruption without structural tells passes silently - the pin is the cure`() {
        val dir = tmp.newFolder()
        val bytes = onnxBytes()
        writeOnnx(dir, "encoder.int8.onnx", bytes.also { it[1000] = 0x7f })

        // No pin: structural checks see a plausible ONNX. This documents the
        // boundary honestly - same-length bit rot is only catchable by hash,
        // which is why the repos we publish get pinned (TASK-479c).
        val failures = ModelDirIntegrity.verify(dir, variant(CatalogFile("encoder.int8.onnx")))

        assertTrue(failures.isEmpty())
    }

    /**
     * TASK-482: the reload cache's conscious boundary, as a pin. A warm cache
     * answers by (path, length, lastModified), so corruption that preserves
     * all three after one clean verify is invisible until the process
     * restarts; the fresh-cache case right after proves the pin itself still
     * catches those bytes, and a stat change (any rewrite/heal/re-download)
     * re-verifies even on the warm cache.
     */
    @Test
    fun `cached verdicts survive stat-preserving bit rot but invalidate on any stat change`() {
        val dir = tmp.newFolder()
        val goodBytes = onnxBytes()
        val file = writeOnnx(dir, "encoder.int8.onnx", goodBytes)
        val pins = variant(CatalogFile("encoder.int8.onnx", sha256 = sha256ForTest(goodBytes)))
        val cache = ModelDirIntegrity.PinVerdictCache()

        assertTrue(ModelDirIntegrity.verify(dir, pins, pinCache = cache).isEmpty())

        // Warm cache, unchanged stats: the cached verdict answers (boundary).
        val mtime = file.lastModified()
        file.writeBytes(corrupt(goodBytes))
        file.setLastModified(mtime)
        assertTrue(
            "warm cache must answer without re-hashing (documented boundary)",
            ModelDirIntegrity.verify(dir, pins, pinCache = cache).isEmpty())

        // Same bytes, fresh cache: the pin catches them.
        assertEquals(
            1,
            ModelDirIntegrity.verify(dir, pins, pinCache = ModelDirIntegrity.PinVerdictCache()).size)

        // Any stat change re-verifies even on the warm cache.
        file.setLastModified(mtime + 1_000)
        val failures = ModelDirIntegrity.verify(dir, pins, pinCache = cache)
        assertEquals(listOf("encoder.int8.onnx"), failures.map { it.file.name })
    }

    /**
     * TASK-482 review: a transient listing failure must read as UNREADABLE,
     * not corruption - at the load gate a genuinely empty dir is unreachable
     * (the completeness checks fail first), so a null listFiles (EIO on
     * sdcardfs/FUSE, fd exhaustion) mistyped as "corrupt" would make the
     * heal delete a healthy model directory. Simulated with a chmod-000 dir.
     */
    @Test
    fun `an unreadable directory is a read failure, not a corruption verdict`() {
        val dir = tmp.newFolder()
        java.nio.file.Files.setPosixFilePermissions(
            dir.toPath(),
            java.nio.file.attribute.PosixFilePermissions.fromString("---------"),
        )
        try {
            val verdict = ModelDirIntegrity.split(
                ModelDirIntegrity.verify(dir, variant(CatalogFile("encoder.int8.onnx"))))
            assertTrue(
                "expected an unreadable finding, got ${verdict.corrupt}",
                verdict.corrupt.isEmpty())
            assertEquals(1, verdict.unreadable.size)
        } finally {
            java.nio.file.Files.setPosixFilePermissions(
                dir.toPath(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"),
            )
        }
    }

    /**
     * TASK-482 review round: a DIFFERENT pin against unchanged stats must
     * re-hash - a variant update or re-import rewrites the pin, and the warm
     * verdict is only good for the pin it verified.
     */
    @Test
    fun `a changed pin re-verifies even on the warm cache`() {
        val dir = tmp.newFolder()
        val goodBytes = onnxBytes()
        writeOnnx(dir, "encoder.int8.onnx", goodBytes)
        val cache = ModelDirIntegrity.PinVerdictCache()
        val goodPin = variant(CatalogFile("encoder.int8.onnx", sha256 = sha256ForTest(goodBytes)))
        val otherPin = variant(CatalogFile("encoder.int8.onnx", sha256 = sha256ForTest(corrupt(goodBytes))))

        assertTrue(ModelDirIntegrity.verify(dir, goodPin, pinCache = cache).isEmpty())
        assertEquals(1, ModelDirIntegrity.verify(dir, otherPin, pinCache = cache).size)
    }

    /**
     * TASK-482: the external backend's pin shape (record.files -> name to
     * sha) through the shared pass: only a wrong pin fails, a missing file is
     * the completeness layer's business, an unpinned name is not checked.
     */
    @Test
    fun `verifyPins reports exactly the mismatching pin`() {
        val dir = tmp.newFolder()
        // Distinct bytes per file: onnxBytes() alone is deterministic, so two
        // files written from it share one hash and a "wrong" pin built from
        // it would accidentally be right.
        val encoderBytes = onnxBytes().also { it[1000] = 0x11 }
        val decoderBytes = onnxBytes().also { it[1000] = 0x22 }
        writeOnnx(dir, "encoder.int8.onnx", encoderBytes)
        writeOnnx(dir, "decoder.int8.onnx", decoderBytes)

        val failures = ModelDirIntegrity.verifyPins(
            dir,
            mapOf(
                "encoder.int8.onnx" to sha256ForTest(onnxBytes().also { it[1000] = 0x33 }), // wrong pin
                "decoder.int8.onnx" to sha256ForTest(decoderBytes),                          // correct pin
                "joiner.int8.onnx" to "00",                                          // not on disk
            ),
            ModelDirIntegrity.PinVerdictCache(),
        )

        assertEquals(listOf("encoder.int8.onnx"), failures.map { it.file.name })
        assertTrue(failures.single().reason.contains("SHA-256"))
    }

    // ---- shipped-pin history (TASK-1226 slice 1) ----

    @Test
    fun `bytes matching an older shipped pin in the history pass the gate`() {
        val dir = tmp.newFolder()
        // The install holds the OLD shipped revision; the catalog re-pinned
        // to new bytes. The history row keeps the install loading (the
        // 1.19.2 transition class, TASK-1222's cost made moot).
        val oldBytes = onnxBytes().also { it[1000] = 0x41 }
        val newBytes = onnxBytes().also { it[1000] = 0x42 }
        writeOnnx(dir, "encoder.int8.onnx", oldBytes)
        File(dir, "encoder.int8.onnx.size").writeText(oldBytes.size.toString())

        val failures = ModelDirIntegrity.verify(dir, variant(
            CatalogFile(
                "encoder.int8.onnx",
                sha256 = sha256ForTest(newBytes),
                pinHistory = listOf(
                    CatalogPin("encoder.int8.onnx", sha256ForTest(oldBytes), oldBytes.size.toLong())),
            )))

        assertTrue("an old-pin install must keep loading, got $failures", failures.isEmpty())
    }

    @Test
    fun `bytes matching no accepted sha still fail with the history present`() {
        val dir = tmp.newFolder()
        val oldBytes = onnxBytes().also { it[1000] = 0x41 }
        // Neither the current pin nor the history row: unknown bytes fail
        // exactly as before (the history widens acceptance, never removes
        // the mismatch verdict).
        writeOnnx(dir, "encoder.int8.onnx", onnxBytes().also { it[1000] = 0x7f })
        File(dir, "encoder.int8.onnx.size").writeText(oldBytes.size.toString())

        val failures = ModelDirIntegrity.verify(dir, variant(
            CatalogFile(
                "encoder.int8.onnx",
                sha256 = sha256ForTest(onnxBytes().also { it[1000] = 0x42 }),
                pinHistory = listOf(CatalogPin("encoder.int8.onnx", sha256ForTest(oldBytes))),
            )))

        assertEquals(listOf("encoder.int8.onnx"), failures.map { it.file.name })
        assertTrue(failures.single().reason.contains("SHA-256"))
    }

    @Test
    fun `acceptablePinSets lists current-then-history and skips unpinned files`() {
        val variant = variant(
            CatalogFile(
                "encoder.int8.onnx",
                sha256 = "c".repeat(64),
                pinHistory = listOf(CatalogPin("encoder.int8.onnx", "b".repeat(64))),
            ),
            CatalogFile("unpinned.onnx"),
        )

        assertEquals(
            mapOf("encoder.int8.onnx" to listOf("c".repeat(64), "b".repeat(64))),
            ModelDirIntegrity.acceptablePinSets(variant))
    }

    @Test
    fun `verifyPinsAccepted accepts any revision and a changed set re-verifies on the warm cache`() {
        val dir = tmp.newFolder()
        val oldBytes = onnxBytes().also { it[1000] = 0x11 }
        writeOnnx(dir, "encoder.int8.onnx", oldBytes)
        val cache = ModelDirIntegrity.PinVerdictCache()

        val oldSet = mapOf("encoder.int8.onnx" to listOf("b".repeat(64), sha256ForTest(oldBytes)))
        assertTrue(ModelDirIntegrity.verifyPinsAccepted(dir, oldSet, cache).isEmpty())

        // A warm cache answers only for the set it verified: a GROWN set
        // (a new shipped revision appended) re-hashes and still accepts.
        val grownSet = mapOf(
            "encoder.int8.onnx" to listOf("b".repeat(64), sha256ForTest(oldBytes), "d".repeat(64)))
        assertTrue(ModelDirIntegrity.verifyPinsAccepted(dir, grownSet, cache).isEmpty())

        // A set that no longer contains the on-disk sha re-verifies and fails.
        val wrongSet = mapOf("encoder.int8.onnx" to listOf("b".repeat(64)))
        assertEquals(1, ModelDirIntegrity.verifyPinsAccepted(dir, wrongSet, cache).size)
    }

    // ==================== TASK-1226 slice 3: the acceptance union ====================

    /** Isolates the process-wide acceptance store per test. */
    @org.junit.Before
    fun resetAcceptanceStore() {
        com.antivocale.app.data.download.RevisionAcceptanceStore
            .resetForTest(tmp.newFolder())
    }

    @Test
    fun `bytes of a revision accepted through the update flow load through the gate composition`() {
        val dir = tmp.newFolder()
        val newBytes = onnxBytes().also { it[1000] = 0x55 }
        writeOnnx(dir, "encoder.int8.onnx", newBytes)
        File(dir, "encoder.int8.onnx.size").writeText(newBytes.size.toString())
        com.antivocale.app.data.download.RevisionAcceptanceStore.record(
            "test", "encoder.int8.onnx", sha256ForTest(newBytes))

        val failures = ModelDirIntegrity.verifyAccepted(
            dir, ModelDirIntegrity.healedAcceptablePinSets(variant(
                CatalogFile("encoder.int8.onnx", sha256 = sha256ForTest(onnxBytes().also { it[1000] = 0x42 })))))

        assertTrue("an accepted-revision install must keep loading, got $failures", failures.isEmpty())
    }

    @Test
    fun `old bytes keep passing with the acceptance record present - the union is additive`() {
        val dir = tmp.newFolder()
        val currentBytes = onnxBytes().also { it[1000] = 0x42 }
        writeOnnx(dir, "encoder.int8.onnx", currentBytes)
        File(dir, "encoder.int8.onnx.size").writeText(currentBytes.size.toString())
        // The user accepted a NEW revision (a different sha) but the update
        // has not landed yet: the disk still holds the current pin's bytes.
        com.antivocale.app.data.download.RevisionAcceptanceStore.record(
            "test", "encoder.int8.onnx", "e".repeat(64))

        val failures = ModelDirIntegrity.verifyAccepted(
            dir, ModelDirIntegrity.healedAcceptablePinSets(variant(
                CatalogFile("encoder.int8.onnx", sha256 = sha256ForTest(currentBytes)))))

        assertTrue("the current pin must stay in the accepted set after a tap, got $failures",
            failures.isEmpty())
    }

    @Test
    fun `the composition feeds the probe baseline - no re-offer after an accepted update`() {
        val newBytes = onnxBytes().also { it[1000] = 0x55 }
        val newSha = sha256ForTest(newBytes)
        com.antivocale.app.data.download.RevisionAcceptanceStore.record(
            "test", "encoder.int8.onnx", newSha)
        val v = variant(
            CatalogFile("encoder.int8.onnx", sha256 = sha256ForTest(onnxBytes().also { it[1000] = 0x42 })))

        val acceptable = ModelDirIntegrity.healedAcceptablePinSets(v).getValue("encoder.int8.onnx")

        // The probe reads the SAME composition the gate verifies against:
        // after the update lands, the branch's new bytes read Unchanged.
        assertTrue(newSha in acceptable)
        assertEquals(
            com.antivocale.app.data.download.RevisionProbeResult.Unchanged,
            com.antivocale.app.data.download.RevisionProbe.evaluate(
                com.antivocale.app.data.download.RevisionProbe.RemoteFileMetadata(newSha, 1L),
                acceptable))
        // Newest-first: the accepted revision leads the list.
        assertEquals(newSha, acceptable.first())
    }
}
