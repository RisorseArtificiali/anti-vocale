package com.antivocale.app.data.download

import com.antivocale.app.transcription.sha256ForTest
import io.mockk.coEvery
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * TASK-1226 slice 3 (AC#4, ACCETTARE), redesigned by TASK-1351: the
 * revision-update runner. The contract these tests pin, in the
 * maintainer's words: the old revision stays usable until the new one is
 * fully verified, and a different byte fails with the old variant intact.
 *
 * TASK-1351's redesign: the staging dir holds ONLY the drifted files
 * (Android's SELinux neverallows hard links for app domains - AOSP
 * private/app_neverallows.te since 6.0 - so the P1 link plan could never
 * link on the platform the app ships on, and the copy fallback silently
 * wrote the whole variant). After verify and validate, the UNCHANGED
 * files MOVE from the live dir into the staging by RENAME (metadata only:
 * same inode, same mtime, zero bytes written), then the two directory
 * renames swap the whole revision in. The crash windows and the in-process
 * failure/cancel arms roll back through the SAME restore moves the
 * startup recovery runs ([RevisionUpdateRecovery]).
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
        live = File(storage, "model-v1")
        plantLiveFixture()
    }

    /** The OLD-revision live dir: one drifted file, one stable, sidecars, a supplement. */
    private fun plantLiveFixture() {
        live.mkdirs()
        File(live, driftedName).writeBytes(oldBytes())
        File(live, "$driftedName.size").writeText(oldBytes().size.toString())
        File(live, stableName).writeBytes(onnx(0x33))
        File(live, "$stableName.size").writeText(onnx(0x33).size.toString())
        File(live, "supplement.vocab").writeText("vocab")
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
        drifted: Map<String, String> = mapOf(driftedName to sha256ForTest(newBytes())),
        usableSpace: () -> Long = { Long.MAX_VALUE },
    ) = RevisionUpdateRunner(
        liveDir = live,
        drifted = drifted,
        branchUrls = drifted.keys.associateWith { "https://huggingface.co/org/repo/resolve/main/$it" },
        driftedSizes = drifted.keys.associateWith { 2048L },
        requiredFiles = setOf(driftedName, stableName),
        usableSpace = usableSpace,
    )

    /** The unix inode when the local filesystem exposes it, else null. */
    private fun inodeOf(f: File): Any? = runCatching {
        Files.readAttributes(f.toPath(), BasicFileAttributes::class.java).fileKey()
    }.getOrNull()

    @Test
    fun `success swaps the drifted file in and keeps the live dir's other content`() = runTest {
        val urls = stubLanding { newBytes() }
        val stable = File(live, stableName)
        val stableMtime = stable.lastModified()
        val stableInode = inodeOf(stable)

        val result = runner().run()

        assertTrue("expected success, got: ${result.exceptionOrNull()}", result.isSuccess)
        // The drifted file carries the new bytes...
        assertEquals(sha256ForTest(newBytes()), HashVerifier.sha256(File(live, driftedName)))
        // ...the stable file is UNCHANGED, carried over BY RENAME: same
        // content, same mtime, same inode where the filesystem exposes one
        // (the load gate's warm cache keeps answering; TASK-1351's AC#4 is
        // the same observation on the emulator).
        assertEquals(sha256ForTest(onnx(0x33)), HashVerifier.sha256(stable))
        assertEquals(stableMtime, stable.lastModified())
        if (stableInode != null) {
            assertEquals("the unchanged file must keep its inode (rename, not copy)",
                stableInode, inodeOf(stable))
        }
        assertEquals("vocab", File(live, "supplement.vocab").readText())
        // The drifted file downloaded from the BRANCH url (resolve/main),
        // never a frozen resolve/<sha> pin.
        assertEquals(listOf("https://huggingface.co/org/repo/resolve/main/$driftedName"), urls)
        // No staging or old siblings survive the completed swap.
        assertFalse(File(storage, "model-v1-update").exists())
        assertFalse(File(storage, "model-v1-old").exists())
    }

    @Test
    fun `no second copy of the variant is ever written - the budget covers only the drifted bytes`() = runTest {
        // A space oracle that could never fit a copy of the whole dir:
        // only the drifted download's budget exists. The redesign writes
        // NOTHING but the drifted bytes (the unchanged files move by
        // rename), so the update must succeed where any whole-dir staging
        // would fail the pre-flight (the TASK-1351 premise, now literal).
        stubLanding { newBytes() }
        val usable = 2048L * 2 // drifted bytes * ~1.1 + slack, far below the dir's total

        val result = runner(usableSpace = { usable }).run()

        assertTrue("the update must not need the whole dir's bytes: " +
            result.exceptionOrNull(), result.isSuccess)
        assertEquals(sha256ForTest(newBytes()), HashVerifier.sha256(File(live, driftedName)))
    }

    @Test
    fun `a wrong byte fails the verification with the live dir intact`() = runTest {
        stubLanding { onnx(0x99) } // same length, valid header, NOT the probe sha

        val result = runner().run()

        assertTrue("expected failure", result.isFailure)
        assertTrue(result.exceptionOrNull()?.message!!.contains("SHA"))
        // The live dir is INTACT: the old bytes still load (mockup state 4).
        assertEquals(sha256ForTest(oldBytes()), HashVerifier.sha256(File(live, driftedName)))
        assertEquals(sha256ForTest(onnx(0x33)), HashVerifier.sha256(File(live, stableName)))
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
        assertEquals(sha256ForTest(oldBytes()), HashVerifier.sha256(File(live, driftedName)))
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
        assertEquals(sha256ForTest(newBytes()), HashVerifier.sha256(File(live, driftedName)))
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
        assertEquals(sha256ForTest(oldBytes()), HashVerifier.sha256(File(live, driftedName)))
        assertFalse(File(storage, "model-v1-update").exists())
    }

    @Test
    fun `a cancelled update cleans the staging dir and reports cancellation`() = runTest {
        stubLanding { newBytes() }

        val cancelledResult = runner().run(isCancelled = { true })

        assertTrue(cancelledResult.isFailure)
        assertTrue(cancelledResult.exceptionOrNull() is DownloadException.Cancelled)
        assertEquals(sha256ForTest(oldBytes()), HashVerifier.sha256(File(live, driftedName)))
        assertFalse(File(storage, "model-v1-update").exists())
    }

    /**
     * TASK-1351 (coordinator condition e): the cooperative cancel is
     * honoured BETWEEN the c1 renames, and the cancel closes in ROLLBACK.
     * The cancel flag trips the moment the first unchanged file has landed
     * in the staging dir (an observable side effect of the move), so the
     * runner must stop mid-c1, move everything back, and answer Cancelled
     * with a live dir byte-identical to the old revision.
     */
    @Test
    fun `a cancel between the c1 renames rolls the moves back and ends cancelled`() = runTest {
        stubLanding { newBytes() }
        val staging = File(storage, "model-v1-update")

        val result = runner().run(
            isCancelled = { File(staging, stableName).exists() })

        assertTrue("expected failure, got: ${result.exceptionOrNull()}", result.isFailure)
        assertTrue("expected cancellation, got: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is DownloadException.Cancelled)
        // The live dir is the COMPLETE old revision again: the moved files
        // came back, the drifted file never changed.
        assertEquals(sha256ForTest(oldBytes()), HashVerifier.sha256(File(live, driftedName)))
        assertEquals(sha256ForTest(onnx(0x33)), HashVerifier.sha256(File(live, stableName)))
        assertEquals("vocab", File(live, "supplement.vocab").readText())
        assertTrue(File(live, "$stableName.size").isFile)
        // No twins survive the rollback.
        assertFalse(staging.exists())
        assertFalse(File(storage, "model-v1-old").exists())
    }

    /**
     * Code-review F2's runner half: a drifted file with NO live homonym
     * (added upstream, or a vanished file the probe re-offers) carries
     * NEW-revision bytes in the staging; the cancel rollback must NEVER
     * drag it into the live dir, or the dir would complete with MIXED
     * revisions (the coordinator's condition c).
     */
    @Test
    fun `a cancel between the c1 renames never restores a downloaded added file into the live dir`() = runTest {
        val addedName = "new-upstream.onnx"
        stubLanding { newBytes() }
        val staging = File(storage, "model-v1-update")
        val drifted = mapOf(
            driftedName to sha256ForTest(newBytes()),
            addedName to sha256ForTest(newBytes()))

        val result = runner(
            drifted = drifted,
            usableSpace = { Long.MAX_VALUE },
        ).run(isCancelled = { File(staging, stableName).exists() })

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is DownloadException.Cancelled)
        // The live dir is the COMPLETE OLD revision and NOTHING else: the
        // added file (no old-revision counterpart) never entered it.
        assertEquals(sha256ForTest(oldBytes()), HashVerifier.sha256(File(live, driftedName)))
        assertEquals(sha256ForTest(onnx(0x33)), HashVerifier.sha256(File(live, stableName)))
        assertEquals("vocab", File(live, "supplement.vocab").readText())
        assertFalse("the added file must not leak into the live dir",
            File(live, addedName).exists())
        assertFalse(staging.exists())
        assertFalse(File(storage, "model-v1-old").exists())
    }

    /**
     * Coordinator round 2, PUNTO 1: a leftover S2 state (a previous attempt
     * died mid-c1, so the staging holds the MOVED unchanged files beside
     * the downloaded drifted ones, and the live dir is partial) must be
     * CLOSED through the recovery core at the runner's entry, never
     * deleted. The twins are the only copies of the moved files: sweeping
     * them would leave the variant unrecoverable short of a full
     * re-download. After the closure the retry proceeds and lands.
     */
    @Test
    fun `a retry over an S2 leftover closes it through recovery and lands without loss`() = runTest {
        stubLanding { newBytes() }
        // The S2 leftover: live = drifted-old only; staging = manifest,
        // drifted-new, and the MOVED stable file + sidecar + supplement.
        live.deleteRecursively()
        live.mkdirs()
        File(live, driftedName).writeBytes(oldBytes())
        File(live, "$driftedName.size").writeText(oldBytes().size.toString())
        val staging = File(storage, "model-v1-update").apply { mkdirs() }
        File(staging, driftedName).writeBytes(newBytes())
        File(staging, "$driftedName.size").writeText(newBytes().size.toString())
        File(staging, stableName).writeBytes(onnx(0x33))
        File(staging, "$stableName.size").writeText(onnx(0x33).size.toString())
        File(staging, "supplement.vocab").writeText("vocab")
        RevisionUpdateManifest.write(staging, setOf(driftedName))

        val result = runner().run()

        assertTrue("expected the retry to land, got: ${result.exceptionOrNull()}", result.isSuccess)
        // The OLD revision was whole again before the new attempt touched
        // anything, then the swap landed the new one COMPLETE.
        assertEquals(sha256ForTest(newBytes()), HashVerifier.sha256(File(live, driftedName)))
        assertEquals(sha256ForTest(onnx(0x33)), HashVerifier.sha256(File(live, stableName)))
        assertEquals("vocab", File(live, "supplement.vocab").readText())
        assertFalse(File(storage, "model-v1-update").exists())
        assertFalse(File(storage, "model-v1-old").exists())
    }

    /**
     * Coordinator round 2, PUNTO 1's refused arm: when the leftover's
     * rollback cannot complete (here: a FILE squats the live dir's name, so
     * the old twin's restore rename refuses), the retry FAILS CLOSED and
     * leaves BOTH twins on disk: deleting them would destroy the only
     * copies of the moved files (the F1 lesson).
     */
    @Test
    fun `a retry over an uncloseable leftover fails closed preserving both twins`() = runTest {
        stubLanding { newBytes() }
        // The uncloseable shape: the live path is a FILE, so R1's
        // old -> live rename refuses.
        live.deleteRecursively()
        live.writeText("not a dir")
        val old = File(storage, "model-v1-old").apply { mkdirs() }
        File(old, driftedName).writeBytes(oldBytes())
        val staging = File(storage, "model-v1-update").apply { mkdirs() }
        File(staging, stableName).writeBytes(onnx(0x33))
        RevisionUpdateManifest.write(staging, setOf(driftedName))

        val result = runner().run()

        assertTrue("expected the fail-closed refusal, got: ${result.getOrNull()}", result.isFailure)
        assertTrue("the refusal must say what happened: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message!!.contains("could not recover"))
        // Nothing deleted, nothing rebuilt: both twins and the squatting
        // file are exactly as the state left them.
        assertTrue("the old twin must survive", old.isDirectory)
        assertTrue("the staging twin must survive", staging.isDirectory)
        assertEquals("not a dir", live.readText())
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

    /**
     * TASK-1351 (coordinator condition c): at EVERY kill point between two
     * renames of c1, the live dir either FAILS the completeness check or
     * is the pure OLD revision, never a complete dir with mixed
     * revisions. The tap's acceptance rows are planted first, because they
     * are what would let the load gate wave a mixed dir through (the
     * per-file shape the design rejected); with the move-then-swap shape
     * the new bytes only ever enter the live path through the whole-dir
     * rename c3, so no kill point can produce the chimera.
     */
    @Test
    fun `no kill point between the c1 renames leaves a complete dir with mixed revisions`() {
        val catalogFiles = listOf(driftedName, stableName)
        val originalShas = catalogFiles.associateWith { HashVerifier.sha256(File(live, it)) }
        val moves = runner().movePlan().map { it.second }

        // Every prefix of the move sequence is a reachable kill state.
        for (killAt in 0..moves.size) {
            // Fresh fixture for each kill point.
            live.deleteRecursively()
            plantLiveFixture()
            val r = runner()
            // The download phase's result: the drifted bytes sit in the
            // staging.
            val staging = File(storage, "model-v1-update")
            staging.mkdirs()
            File(staging, driftedName).writeBytes(newBytes())
            File(staging, "$driftedName.size").writeText(newBytes().size.toString())
            // Apply exactly the first killAt moves through the runner's
            // own primitive (the same call the c1 loop makes per file).
            r.movePlan().take(killAt).forEach { (source, _) -> r.moveToStaging(source) }

            val missing = catalogFiles.filter { !File(live, it).exists() }
            if (missing.isEmpty()) {
                // Completeness would pass: then EVERY catalog file must
                // still be the original (old) revision - a mixed complete
                // dir is exactly the state this test forbids.
                catalogFiles.forEach { name ->
                    assertEquals("killAt=$killAt: $name must keep its old bytes " +
                        "while the dir passes completeness",
                        originalShas[name], HashVerifier.sha256(File(live, name)))
                }
            }
            // And the new bytes never leaked into the live dir at any
            // kill point, whatever completeness says.
            File(live, driftedName).takeIf { it.exists() }?.let {
                assertEquals("killAt=$killAt: the drifted file must keep the old bytes",
                    sha256ForTest(oldBytes()), HashVerifier.sha256(it))
            }
        }
        // The move sequence actually covers the unchanged content: the
        // loop above is meaningful only if c1 moves something.
        assertTrue(moves.isNotEmpty())
        assertTrue(stableName in moves)
        assertTrue(driftedName !in moves)
    }
}
