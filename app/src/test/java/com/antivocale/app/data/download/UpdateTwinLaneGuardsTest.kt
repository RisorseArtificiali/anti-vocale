package com.antivocale.app.data.download

import android.content.Context
import com.antivocale.app.transcription.cleanOrphanedModelDirs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import com.antivocale.app.transcription.sha256ForTest
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * TASK-1351 (coordinator condition a): no lane outside the update machine
 * may DELETE or REBUILD a live dir while its -update or -old twin exists.
 * Each lane's guard is pinned here on real temp directories:
 *
 * - the RE-DOWNLOAD lane ([SherpaOnnxModelDownloader.downloadModel])
 *   settles crash leftovers through the recovery's own arm before it
 *   writes anything, and FAILS CLOSED while an update for the dir is
 *   running in this process;
 * - the DELETE lanes consume the twins through
 *   [UpdateDirNames.deleteTwinsOf], so the startup recovery can never
 *   RESTORE a variant the user deleted (R1's resurrection arm);
 * - the ORPHAN CLEANER never touches a live dir or a twin while the valid
 *   set rides [UpdateDirNames.guarded] (the ModelViewModel sweep's shape).
 */
class UpdateTwinLaneGuardsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true)
    private lateinit var storage: File
    private lateinit var filesDir: File

    private val oldBundle = "the old revision bundle bytes".toByteArray()
    private val newBundle = "the new revision bundle bytes".toByteArray()

    @Before
    fun setUp() {
        storage = tmp.newFolder("storage")
        filesDir = tmp.newFolder("files")
        every { context.applicationContext } returns context
        every { context.filesDir } returns filesDir
        PinOverrides.fetcher = { null }
        RevisionAcceptanceStore.resetForTest(filesDir)
    }

    @After
    fun tearDown() {
        PinOverrides.fetcher = null
        io.mockk.unmockkStatic(::downloadWithRetry)
    }

    private fun config(dirName: String, pin: String? = null) = SherpaOnnxModelConfig<String>(
        tag = "TwinGuardTest",
        modelDirNames = mapOf("k" to dirName),
        hfFileNames = mapOf("k" to listOf("bundle.litertlm")),
        estimatedSizeMB = { 1 },
        modelStorageDir = { storage },
        isValidModel = { dir -> File(dir, "bundle.litertlm").isFile },
        expectedSha256 = if (pin == null) emptyMap()
            else mapOf("k" to mapOf("bundle.litertlm" to pin)),
        hfRepoNames = mapOf("k" to "example/repo"),
    )

    /** A downloader whose download arm records the landed bytes' origin. */
    private fun stubLanding(bytes: ByteArray): MutableList<String> {
        val urls = mutableListOf<String>()
        io.mockk.mockkStatic(::downloadWithRetry)
        coEvery {
            downloadWithRetry(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            val cfg = firstArg<DownloadConfig>()
            urls.add(cfg.url)
            cfg.targetFile.writeBytes(bytes)
            Result.success(cfg.targetFile)
        }
        return urls
    }

    /** The S3 crash leftover: old twin present, live absent, staging present. */
    private fun s3Tree(dirName: String): File {
        val old = File(storage, "$dirName-old").apply { mkdirs() }
        File(old, "bundle.litertlm").writeBytes(oldBundle)
        val staging = File(storage, "$dirName-update").apply { mkdirs() }
        File(staging, "bundle.litertlm").writeBytes(newBundle)
        return File(storage, dirName)
    }

    @Test
    fun `settle answers true on a tree with no twins`() {
        val live = File(storage, "clean-v1").apply { mkdirs() }
        File(live, "bundle.litertlm").writeBytes(oldBundle)

        assertTrue(RevisionUpdateRecovery.settle(live))
        assertTrue(live.isDirectory)
    }

    @Test
    fun `the re-download settles an S3 leftover and early-returns the restored revision`() = runTest {
        val live = s3Tree("cohere-v1")
        val urls = stubLanding(newBundle)

        val result = SherpaOnnxModelDownloader(config("cohere-v1", sha256ForTest(oldBundle)))
            .downloadModel(context, "k")

        // The recovery restored the OLD revision before any write: the
        // download lane found the model installed and early-returned,
        // writing NOTHING (no url fetched, no byte of the staging leak).
        assertTrue("expected success, got: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(oldBundle, File(live, "bundle.litertlm").readBytes())
        assertTrue("the re-download must not fetch while a twin is settleable", urls.isEmpty())
        assertFalse(File(storage, "cohere-v1-old").exists())
        assertFalse(File(storage, "cohere-v1-update").exists())
    }

    @Test
    fun `the re-download fails closed while an update of the dir is running`() {
        val live = File(storage, "cohere-v2").apply { mkdirs() }
        File(live, "bundle.litertlm").writeBytes(oldBundle)
        File(live, "bundle.litertlm.size").writeText(oldBundle.size.toString())
        val staging = File(storage, "cohere-v2-update").apply { mkdirs() }
        val gate = CompletableDeferred<Unit>()
        // FULL-SUITE LESSON (the 1-in-4143 red of the first full run): the
        // parked state must be PROVEN, not inferred from the staging dir's
        // existence (that is a transient on a failure path). The latch
        // counts down inside the stub, so once it opens the runner can
        // only exit through the gate this test controls - the refusal the
        // assertions pin can never ride an early exit.
        val parked = java.util.concurrent.CountDownLatch(1)
        io.mockk.mockkStatic(::downloadWithRetry)
        coEvery {
            downloadWithRetry(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            parked.countDown()
            gate.await(); Result.success(firstArg<DownloadConfig>().targetFile)
        }

        // The runner parks INSIDE its download phase (a real in-flight
        // update: the staging twin exists, the process owns the dir).
        val runner = RevisionUpdateRunner(
            liveDir = live,
            drifted = mapOf("bundle.litertlm" to sha256ForTest(newBundle)),
            branchUrls = mapOf("bundle.litertlm" to "https://example/branch/bundle.litertlm"),
            driftedSizes = mapOf("bundle.litertlm" to newBundle.size.toLong()),
            usableSpace = { Long.MAX_VALUE },
        )
        val updateJob = Thread {
            runBlocking { runner.run() }
        }.also { it.start() }
        try {
            assertTrue("the parked update never entered its download stub",
                parked.await(30, TimeUnit.SECONDS))

            val result = runBlocking {
                SherpaOnnxModelDownloader(config("cohere-v2", sha256ForTest(oldBundle)))
                    .downloadModel(context, "k")
            }

            assertTrue("expected the fail-closed refusal, got: ${result.getOrNull()}",
                result.isFailure)
            assertTrue(result.exceptionOrNull()?.message!!.contains("revision update"))
            // Nothing was rebuilt, nothing deleted: the live bytes and the
            // twins are exactly as the running update left them.
            assertArrayEquals(oldBundle, File(live, "bundle.litertlm").readBytes())
            assertTrue(staging.isDirectory)
        } finally {
            gate.complete(Unit)
            updateJob.join(TimeUnit.SECONDS.toMillis(30))
        }
        // After the update finished (it failed its verification: the stub
        // wrote no bytes through the gate), the lane is settleable again.
        assertTrue(RevisionUpdateRecovery.settle(File(storage, "cohere-v2")))
    }

    @Test
    fun `deleteTwinsOf consumes the twins so the sweep cannot resurrect a deleted variant`() {
        val live = s3Tree("cohere-v3")
        RevisionAcceptanceStore.record("cohere-v3", "bundle.litertlm", sha256ForTest(newBundle))
        assertTrue(UpdateDirNames.hasTwin(live))

        UpdateDirNames.deleteTwinsOf(live)

        assertFalse(UpdateDirNames.hasTwin(live))
        RevisionUpdateRecovery.sweep(storage, setOf("cohere-v3"))
        assertFalse("nothing may resurrect the deleted variant", live.exists())
        assertFalse(File(storage, "cohere-v3-old").exists())
        assertFalse(File(storage, "cohere-v3-update").exists())
    }

    @Test
    fun `without twin consumption the sweep would restore - documented resurrect arm`() {
        // The mirror of the test above: the SAME S3 tree left untouched
        // (the pre-TASK-1351 delete-lane behavior) makes the sweep restore
        // the old twin onto the absent live dir. This pins WHY the delete
        // lanes consume the twins.
        val live = s3Tree("cohere-v4")

        RevisionUpdateRecovery.sweep(storage, setOf("cohere-v4"))

        assertTrue("the sweep's R1 restores the old revision (rollback-only recovery)",
            File(live, "bundle.litertlm").isFile)
        assertArrayEquals(oldBundle, File(live, "bundle.litertlm").readBytes())
    }

    @Test
    fun `the orphan cleaner with the guarded valid set never eats a live dir or a twin`() {
        val live = File(storage, "cohere-v5").apply { mkdirs() }
        File(live, "bundle.litertlm").writeBytes(oldBundle)
        File(storage, "cohere-v5-old").apply { mkdirs() }
            .let { File(it, "bundle.litertlm").writeBytes(oldBundle) }
        File(storage, "cohere-v5-update").apply { mkdirs() }
            .let { File(it, "bundle.litertlm").writeBytes(newBundle) }
        // An unrelated orphan the sweep SHOULD reclaim (the negative
        // control: the guard must not neuter the cleaner).
        File(storage, "stranded-old-layout").apply { mkdirs() }
            .let { File(it, "junk.bin").writeBytes(ByteArray(64)) }

        val reclaimed = cleanOrphanedModelDirs(
            storage, UpdateDirNames.guarded(setOf("cohere-v5")))

        assertTrue(live.isDirectory)
        assertArrayEquals(oldBundle, File(live, "bundle.litertlm").readBytes())
        assertTrue(File(storage, "cohere-v5-old").isDirectory)
        assertTrue(File(storage, "cohere-v5-update").isDirectory)
        assertFalse(File(storage, "stranded-old-layout").exists())
        assertEquals("only the true orphan's bytes may be reclaimed", 64L, reclaimed)
    }
}
