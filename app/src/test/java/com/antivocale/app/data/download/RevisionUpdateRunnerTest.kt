package com.antivocale.app.data.download

import io.mockk.coEvery
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * TASK-1226 slice 3 (AC#4, ACCETTARE): the revision-update runner. The
 * contract these tests pin, in the maintainer's words: the old revision
 * stays usable until the new one is fully verified, and a different byte
 * fails with the old variant intact.
 *
 * The update NEVER writes into the live dir: everything lands in a staging
 * sibling (dirName-update) that swaps in only after the drifted files
 * verify against the probe-asserted sha. P1: the staging dir is NOT a copy
 * of the whole model - unchanged files are HARD-LINKED (same inode, mtime
 * preserved, zero bytes written) with a per-file copy fallback, and the
 * space pre-flight counts only what is really written. P2: the crash
 * windows between the two renames are closed by [RevisionUpdateRecovery].
 * P3: a failed or cancelled update leaves the live dir and the acceptance
 * records exactly as they were before the tap (the records are the
 * ViewModel's to remove; the runner itself never writes them).
 *
 * The HTTP layer is mocked at the shared [downloadWithRetry] seam (the
 * SherpaOnnxModelDownloaderCompletionTest precedent): the stub "lands"
 * chosen bytes and reports success, so these tests isolate the staging,
 * verification, and swap machinery.
 */
class RevisionUpdateRunnerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var storage: File
    private lateinit var live: File

    /** The supplement file the staging must carry over with the update. */
    private lateinit var supplement: File

    private val driftedName = "encoder.int8.onnx"
    private val stableName = "decoder.int8.onnx"

    /** Valid ONNX-looking bytes over the structural floor, distinguishable per test. */
    private fun onnx(marker: Int): ByteArray =
        ByteArray(2048).also { it[0] = 0x08; it[100] = marker.toByte() }

    private fun newBytes() = onnx(0x11)
    private fun oldBytes() = onnx(0x22)

    @Before
    fun setUp() {
        storage = tmp.newFolder("storage")
        live = File(storage, "model-v1").apply { mkdirs() }
        File(live, driftedName).writeBytes(oldBytes())
        File(live, "$driftedName.size").writeText(oldBytes().size.toString())
        File(live, stableName).writeBytes(onnx(0x33))
        File(live, "$stableName.size").writeText(onnx(0x33).size.toString())
        supplement = File(live, "supplement.vocab").apply { writeText("vocab") }
    }

    @After
    fun tearDown() {
        unmockkStatic(::downloadWithRetry)
    }

    /** Lands [bytes] for whichever file the runner asks for, recording the URLs. */
    private fun stubLanding(bytes: () -> ByteArray): MutableList<String> {
        val urls = mutableListOf<String>()
        mockkStatic(::downloadWithRetry)
        coEvery {
            downloadWithRetry(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            val cfg = firstArg<DownloadConfig>()
            urls.add(cfg.url)
            cfg.targetFile.writeBytes(bytes())
            Result.success(cfg.targetFile)
        }
        return urls
    }

    private fun runner(
        drifted: Map<String, String> = mapOf(driftedName to sha256(newBytes())),
        usableSpace: () -> Long = { Long.MAX_VALUE },
        hardLink: (File, File) -> Boolean = ::linkOrFalse,
    ) = RevisionUpdateRunner(
        liveDir = live,
        drifted = drifted,
        branchUrls = drifted.keys.associateWith { "https://huggingface.co/org/repo/resolve/main/$it" },
        driftedSizes = drifted.keys.associateWith { 2048L },
        requiredFiles = setOf(driftedName, stableName),
        usableSpace = usableSpace,
        hardLink = hardLink,
    )

    private fun sha256(b: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test
    fun `success swaps the drifted file in and keeps the live dir's other content`() = runTest {
        val urls = stubLanding { newBytes() }
        val stableMtime = File(live, stableName).lastModified()

        val result = runner().run()

        assertTrue("expected success, got: ${result.exceptionOrNull()}", result.isSuccess)
        // The drifted file carries the new bytes...
        assertEquals(sha256(newBytes()), sha256(File(live, driftedName).readBytes()))
        // ...the stable file is UNCHANGED (same content, hard-link carry-over
        // preserves mtime so the load gate's cache does not force a re-hash),
        // and the supplement rode along.
        assertEquals(sha256(onnx(0x33)), sha256(File(live, stableName).readBytes()))
        assertEquals(stableMtime, File(live, stableName).lastModified())
        assertEquals("vocab", File(live, "supplement.vocab").readText())
        // The drifted file downloaded from the BRANCH url (resolve/main),
        // never a frozen resolve/<sha> pin.
        assertEquals(listOf("https://huggingface.co/org/repo/resolve/main/$driftedName"), urls)
        // No staging or old siblings survive the completed swap.
        assertFalse(File(storage, "model-v1-update").exists())
        assertFalse(File(storage, "model-v1-old").exists())
    }

    @Test
    fun `the staging hard-links unchanged files - zero bytes written for them`() = runTest {
        // A space oracle that could never fit a copy of the stable file:
        // only the drifted download's budget exists. If the runner tried to
        // COPY the whole dir (the pre-P1 shape), the pre-flight would fail.
        stubLanding { newBytes() }
        val usable = 2048L * 2 // drifted bytes * ~1.1 + slack, far below the dir's total

        val result = runner(usableSpace = { usable }).run()

        assertTrue("hard-linked staging must not need the whole dir's bytes: " +
            result.exceptionOrNull(), result.isSuccess)
        assertEquals(sha256(newBytes()), sha256(File(live, driftedName).readBytes()))
    }

    @Test
    fun `the copy fallback materializes unchanged files and space-checks what it writes`() = runTest {
        stubLanding { newBytes() }
        // The link seam "fails" for every file: the runner must fall back to
        // copies, and a space oracle that cannot fit them must fail the
        // update with the live dir intact (P1: the fallback branch's check
        // counts the bytes really written).
        val result = runner(
            usableSpace = { 100L },
            hardLink = { _, _ -> false },
        ).run()

        assertTrue("expected failure", result.isFailure)
        assertTrue(result.exceptionOrNull()?.message!!.contains("Insufficient storage"))
        // Live dir untouched by the failed materialize.
        assertEquals(sha256(oldBytes()), sha256(File(live, driftedName).readBytes()))
        assertEquals(sha256(onnx(0x33)), sha256(File(live, stableName).readBytes()))
        assertFalse(File(storage, "model-v1-update").exists())
    }

    @Test
    fun `the copy fallback succeeds when the space covers the copies`() = runTest {
        stubLanding { newBytes() }
        val stableMtime = File(live, stableName).lastModified()

        val result = runner(hardLink = { _, _ -> false }).run()

        assertTrue("expected success, got: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(sha256(newBytes()), sha256(File(live, driftedName).readBytes()))
        assertEquals(sha256(onnx(0x33)), sha256(File(live, stableName).readBytes()))
        // A copy preserves content but nothing promises mtime; only the
        // content contract is pinned here.
        assertFalse(File(storage, "model-v1-update").exists())
    }

    @Test
    fun `a wrong byte fails the verification with the live dir intact`() = runTest {
        stubLanding { onnx(0x99) } // same length, valid header, NOT the probe sha

        val result = runner().run()

        assertTrue("expected failure", result.isFailure)
        assertTrue(result.exceptionOrNull()?.message!!.contains("SHA"))
        // The live dir is INTACT: the old bytes still load (mockup state 4).
        assertEquals(sha256(oldBytes()), sha256(File(live, driftedName).readBytes()))
        assertEquals(sha256(onnx(0x33)), sha256(File(live, stableName).readBytes()))
        assertEquals("vocab", File(live, "supplement.vocab").readText())
        // Only the staging dir was deleted.
        assertFalse(File(storage, "model-v1-update").exists())
        assertFalse(File(storage, "model-v1-old").exists())
    }

    @Test
    fun `insufficient space for the drifted download fails with the live dir intact`() = runTest {
        stubLanding { newBytes() }

        val result = runner(usableSpace = { 10L }).run()

        assertTrue("expected failure", result.isFailure)
        assertTrue(result.exceptionOrNull()?.message!!.contains("Insufficient storage"))
        assertEquals(sha256(oldBytes()), sha256(File(live, driftedName).readBytes()))
        assertFalse(File(storage, "model-v1-update").exists())
    }

    @Test
    fun `a pre-existing orphan staging dir from an earlier crash is swept before the update`() = runTest {
        File(storage, "model-v1-update").apply {
            mkdirs(); File(this, driftedName).writeText("orphan junk")
        }
        stubLanding { newBytes() }

        val result = runner().run()

        assertTrue(result.isSuccess)
        assertEquals(sha256(newBytes()), sha256(File(live, driftedName).readBytes()))
        // The junk never mixed into the new staging: verification passed.
    }

    @Test
    fun `a download failure cleans only the staging dir`() = runTest {
        mockkStatic(::downloadWithRetry)
        coEvery {
            downloadWithRetry(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns Result.failure(Exception("network died"))

        val result = runner().run()

        assertTrue(result.isFailure)
        assertEquals("network died", result.exceptionOrNull()?.message)
        assertEquals(sha256(oldBytes()), sha256(File(live, driftedName).readBytes()))
        assertFalse(File(storage, "model-v1-update").exists())
    }

    @Test
    fun `a cancelled update cleans the staging dir and reports cancellation`() = runTest {
        stubLanding { newBytes() }

        val cancelledResult = runner().run(isCancelled = { true })

        assertTrue(cancelledResult.isFailure)
        assertTrue(cancelledResult.exceptionOrNull() is DownloadException.Cancelled)
        assertEquals(sha256(oldBytes()), sha256(File(live, driftedName).readBytes()))
        assertFalse(File(storage, "model-v1-update").exists())
    }

    @Test
    fun `a live dir missing files fails without touching anything`() = runTest {
        File(live, stableName).delete()
        stubLanding { newBytes() }

        val result = runner().run()

        assertTrue(result.isFailure)
        assertFalse(File(storage, "model-v1-update").exists())
    }

    @Test
    fun `progress rides the aggregated drifted-bytes state`() = runTest {
        stubLanding { newBytes() }
        val states = mutableListOf<DownloadState>()

        runner().run(onStateChange = { states.add(it) })

        assertTrue(states.any { it is DownloadState.Downloading })
    }
}

/**
 * P2: the startup recovery for the two-rename swap window and the crash
 * windows around it. A kill between "live -> old" and "staging -> live"
 * leaves the app with NO live dir: the recovery renames the old bytes back.
 * A leftover staging dir is an update that never completed: it is deleted
 * and its acceptance rows pruned. A leftover old dir next to a live one is
 * a completed swap whose cleanup died: the old dir goes, the records stay.
 */
class RevisionUpdateRecoveryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var storage: File
    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = tmp.newFolder("files")
        storage = tmp.newFolder("storage")
    }

    private fun onnx(marker: Byte): ByteArray = ByteArray(2048).also { it[0] = 0x08; it[100] = marker }

    private fun sha256(b: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun dir(name: String, vararg files: Pair<String, ByteArray>): File =
        File(storage, name).apply {
            mkdirs()
            files.forEach { (n, b) -> File(this, n).writeBytes(b) }
        }

    @Test
    fun `live missing and old present renames the old dir back`() {
        val oldBytes = onnx(0x22)
        dir("model-v1-old", "encoder.int8.onnx" to oldBytes)
        dir("model-v1-update", "encoder.int8.onnx" to onnx(0x11))
        RevisionAcceptanceStore.resetForTest(filesDir)
        RevisionAcceptanceStore.record("model-v1", "encoder.int8.onnx", sha256(onnx(0x11)))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        // The OLD bytes are the live bytes again; the incomplete staging
        // went; the acceptance row for the never-landed revision pruned.
        assertTrue(File(storage, "model-v1").isDirectory)
        assertEquals(sha256(oldBytes), sha256(File(storage, "model-v1/encoder.int8.onnx").readBytes()))
        assertFalse(File(storage, "model-v1-old").exists())
        assertFalse(File(storage, "model-v1-update").exists())
        assertTrue(RevisionAcceptanceStore.accepted("model-v1", "encoder.int8.onnx").isEmpty())
    }

    @Test
    fun `a leftover staging dir with live present is deleted and its stale rows pruned`() {
        val liveBytes = onnx(0x22)
        dir("model-v1", "encoder.int8.onnx" to liveBytes)
        dir("model-v1-update", "encoder.int8.onnx" to onnx(0x11))
        RevisionAcceptanceStore.resetForTest(filesDir)
        RevisionAcceptanceStore.record("model-v1", "encoder.int8.onnx", sha256(onnx(0x11)))
        RevisionAcceptanceStore.record("model-v1", "encoder.int8.onnx", sha256(liveBytes))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        // The live bytes are untouched; only the row describing them stays.
        assertEquals(sha256(liveBytes), sha256(File(storage, "model-v1/encoder.int8.onnx").readBytes()))
        assertFalse(File(storage, "model-v1-update").exists())
        assertEquals(
            listOf(sha256(liveBytes)),
            RevisionAcceptanceStore.accepted("model-v1", "encoder.int8.onnx"))
    }

    @Test
    fun `live and old present is a completed swap - old deleted, records kept`() {
        val newBytes = onnx(0x11)
        dir("model-v1", "encoder.int8.onnx" to newBytes)
        dir("model-v1-old", "encoder.int8.onnx" to onnx(0x22))
        RevisionAcceptanceStore.resetForTest(filesDir)
        RevisionAcceptanceStore.record("model-v1", "encoder.int8.onnx", sha256(newBytes))

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertEquals(sha256(newBytes), sha256(File(storage, "model-v1/encoder.int8.onnx").readBytes()))
        assertFalse(File(storage, "model-v1-old").exists())
        assertEquals(
            listOf(sha256(newBytes)),
            RevisionAcceptanceStore.accepted("model-v1", "encoder.int8.onnx"))
    }

    @Test
    fun `a healthy tree is a no-op`() {
        val bytes = onnx(0x22)
        dir("model-v1", "encoder.int8.onnx" to bytes)
        RevisionAcceptanceStore.resetForTest(filesDir)

        RevisionUpdateRecovery.sweep(storage, setOf("model-v1"))

        assertEquals(sha256(bytes), sha256(File(storage, "model-v1/encoder.int8.onnx").readBytes()))
        assertFalse(File(storage, "model-v1-old").exists())
        assertFalse(File(storage, "model-v1-update").exists())
    }

    @Test
    fun `the orphan-cleaner guard names the staging and old twins of every valid dir`() {
        assertEquals(
            setOf("a", "a-update", "a-old", "b", "b-update", "b-old"),
            UpdateDirNames.guarded(setOf("a", "b")))
    }
}
