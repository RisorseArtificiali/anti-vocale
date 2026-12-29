package com.antivocale.app.transcription

import android.content.Context
import com.antivocale.app.data.catalog.BundledCatalog
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TASK-885: the missing-files twin of
 * [TranscriptionOrchestratorCorruptModelTest]. A catalog file that VANISHED
 * after a previously successful download (the 1.14.1 Lenovo crash texture:
 * a listed decoder absent at the native open) must surface the typed
 * [TranscriptionException.MissingModelFiles] verdict and self-heal exactly
 * like corruption: the dir is deleted and the Models tab re-offers the
 * download, instead of the pre-885 generic ModelLoadError that wedged the
 * entry until a manual delete.
 *
 * Same harness discipline as the corrupt test: the only mocked hop
 * delegates to a REAL [SherpaBackend.initialize], whose completeness layer
 * fails before any native construction (JVM-safe by construction).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptionOrchestratorMissingModelTest : TranscriptionOrchestratorTestBase() {

    private val tempDirs = mutableListOf<File>()

    override fun baseSetUp() {
        super.baseSetUp()
        every { preferencesManager.inferenceProvider } returns flowOf("auto")
        every { preferencesManager.transcriptionLanguage } returns flowOf("auto")
    }

    @After
    fun tearDown() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    /**
     * A turbo variant dir with every catalog file EXCEPT the decoder: the
     * dir resolves (name matches a variant dirName) and the encoder/tokens
     * are healthy, so the failure isolates the missing file exactly the way
     * the crash report saw it.
     */
    private fun createTurboDirMissingDecoder(): File {
        val entry = BundledCatalog.byId(BuiltInBackendIds.WHISPER)!!
        val variant = entry.variant("turbo")!!
        val parent = File(System.getProperty("java.io.tmpdir"), "whisper-missing-${System.nanoTime()}")
        parent.mkdirs()
        tempDirs.add(parent)
        val variantDir = File(parent, variant.dirName)
        variantDir.mkdirs()
        variant.files.forEach { f ->
            if (f.name.contains("decoder")) return@forEach // the vanished file
            val file = File(variantDir, f.name)
            if (f.name.endsWith(".onnx")) {
                file.writeBytes(ByteArray(2048).also { it[0] = 0x08 })
            } else {
                file.writeText((1..100).joinToString("\n") { "tok$it $it" })
            }
        }
        return variantDir
    }

    private suspend fun runTextRequest(context: Context, scope: kotlinx.coroutines.CoroutineScope): Result<String> =
        orchestrator.processRequest(
            taskId = "missing-model-test",
            requestType = "text",
            filePath = null,
            overrides = RequestOverrides(prompt = "hi", source = null, sourcePackage = null),
            queuePosition = 1,
            queueTotal = 1,
            context = context,
            cacheDir = File("/cache"),
            listener = listener,
            coroutineScope = scope
        )

    @Test
    fun `missing decoder returns the typed verdict, names the file and deletes the dir`() = runTest {
        val dir = createTurboDirMissingDecoder()
        stubWhisperLoad(dir)
        delegateSetActiveBackendToRealBackend()

        val result = runTextRequest(createMockContext(), this)

        val error = result.exceptionOrNull()
        assertTrue("expected MissingModelFiles, got $error",
            error is TranscriptionException.MissingModelFiles)
        // TASK-887: no sibling here; the re-download copy stays.
        assertFalse("no sibling: the flag must stay off",
            (error as TranscriptionException.MissingModelFiles).switchedToSibling)
        assertTrue("the message must name the vanished file",
            error!!.message!!.contains("turbo-decoder-attn.int8.onnx"))
        assertFalse("the message must name ONLY the absent file (the subset, not the whole catalog)",
            error.message!!.contains("turbo-encoder-attn"))
        assertTrue("the message must say missing",
            error.message!!.contains("missing"))
        assertTrue("the message must say re-download",
            error.message!!.contains("re-download"))
        assertFalse("the wedged model dir must be gone", dir.exists())
        coVerify { preferencesManager.clearSherpaModelPath(BuiltInBackendIds.WHISPER) }
    }

    /**
     * The connect-window arm (TASK-885 review round 2): the .size sidecar is
     * written BEFORE the body file is created, so a download that has not
     * started a file yet leaves it ABSENT WITH its sidecar - the downloader's
     * bookkeeping, not a vanish. Healing here would delete the dir while the
     * parallel file streams are still connecting, evaporating the download.
     */
    @Test
    fun `absent file with its sidecar present is a pending download, not a vanish`() = runTest {
        val entry = BundledCatalog.byId(BuiltInBackendIds.WHISPER)!!
        val variant = entry.variant("turbo")!!
        val parent = File(System.getProperty("java.io.tmpdir"), "whisper-connect-${System.nanoTime()}")
        parent.mkdirs()
        tempDirs.add(parent)
        val variantDir = File(parent, variant.dirName)
        variantDir.mkdirs()
        variant.files.forEach { f ->
            val file = File(variantDir, f.name)
            if (f.name.contains("decoder")) {
                // Connect-window shape: body never created, sidecar promised.
                File("${file.path}.size").writeText("999999999")
            } else if (f.name.endsWith(".onnx")) {
                file.writeBytes(ByteArray(2048).also { it[0] = 0x08 })
            } else {
                file.writeText((1..100).joinToString("\n") { "tok$it $it" })
            }
        }
        stubWhisperLoad(variantDir)
        delegateSetActiveBackendToRealBackend()

        val result = runTextRequest(createMockContext(), this)

        val error = result.exceptionOrNull()
        assertTrue("expected the generic ModelLoadError, got $error",
            error is TranscriptionException.ModelLoadError &&
                error !is TranscriptionException.MissingModelFiles)
        assertTrue("the message must hint at the pending download",
            error!!.message!!.contains("download may still be in progress"))
        assertTrue("the dir must survive (the download still owns it)",
            variantDir.exists())
        coVerify(exactly = 0) { preferencesManager.clearSherpaModelPath(any()) }
    }

    /**
     * The download-in-flight arm (TASK-885 review): a file that EXISTS but
     * is shorter than its .size sidecar is a re-download mid-stream, not an
     * absence. The verdict must stay the generic non-healing ModelLoadError
     * so the heal never deletes the dir out from under the running download
     * (the streamed bytes would keep writing to unlinked inodes and the
     * re-download would silently evaporate).
     */
    @Test
    fun `present but sidecar-short file stays generic and deletes nothing`() = runTest {
        val entry = BundledCatalog.byId(BuiltInBackendIds.WHISPER)!!
        val variant = entry.variant("turbo")!!
        val parent = File(System.getProperty("java.io.tmpdir"), "whisper-inflight-${System.nanoTime()}")
        parent.mkdirs()
        tempDirs.add(parent)
        val variantDir = File(parent, variant.dirName)
        variantDir.mkdirs()
        variant.files.forEach { f ->
            val file = File(variantDir, f.name)
            if (f.name.endsWith(".onnx")) {
                if (f.name.contains("decoder")) {
                    // Mid-download shape: present, tiny, sidecar promises more.
                    file.writeBytes(ByteArray(16).also { it[0] = 0x08 })
                    File("${file.path}.size").writeText("999999999")
                } else {
                    file.writeBytes(ByteArray(2048).also { it[0] = 0x08 })
                }
            } else {
                file.writeText((1..100).joinToString("\n") { "tok$it $it" })
            }
        }
        stubWhisperLoad(variantDir)
        delegateSetActiveBackendToRealBackend()

        val result = runTextRequest(createMockContext(), this)

        val error = result.exceptionOrNull()
        assertTrue("expected the generic ModelLoadError, got $error",
            error is TranscriptionException.ModelLoadError &&
                error !is TranscriptionException.MissingModelFiles)
        assertTrue("the message must hint at the in-flight download",
            error!!.message!!.contains("download may still be in progress"))
        assertTrue("the dir must survive (the download is still writing it)",
            variantDir.exists())
        coVerify(exactly = 0) { preferencesManager.clearSherpaModelPath(any()) }
    }

    /**
     * The healthy-sibling heal branch for the missing verdict (mirrors the
     * corrupt sibling test): a healthy small variant in the storage root
     * must survive the heal and be re-saved as the active path, so the next
     * request switches to it instead of wedging on the gutted turbo dir.
     */
    @Test
    fun `heal with a healthy sibling variant re-saves the sibling path`() = runTest {
        val context = createMockContext()
        val entry = BundledCatalog.byId(BuiltInBackendIds.WHISPER)!!
        val storageRoot = File(context.filesDir, entry.storageDir ?: BuiltInBackendIds.WHISPER)
        storageRoot.mkdirs()
        tempDirs.add(storageRoot.parentFile)
        val small = entry.variant("small")!!
        val smallDir = File(storageRoot, small.dirName)
        smallDir.mkdirs()
        small.files.forEach { f ->
            val file = File(smallDir, f.name)
            if (f.name.endsWith(".onnx")) {
                file.writeBytes(ByteArray(2048).also { it[0] = 0x08 })
            } else {
                file.writeText((1..100).joinToString("\n") { "tok$it $it" })
            }
        }
        // Gutted turbo (decoder absent) saved as the active path, inside the
        // same storage root so the heal's delete targets the real location.
        val turbo = entry.variant("turbo")!!
        val turboDir = File(storageRoot, turbo.dirName)
        turboDir.mkdirs()
        turbo.files.forEach { f ->
            if (f.name.contains("decoder")) return@forEach
            val file = File(turboDir, f.name)
            if (f.name.endsWith(".onnx")) {
                file.writeBytes(ByteArray(2048).also { it[0] = 0x08 })
            } else {
                file.writeText((1..100).joinToString("\n") { "tok$it $it" })
            }
        }
        stubWhisperLoad(turboDir)
        delegateSetActiveBackendToRealBackend(healthyDir = smallDir)

        val result = runTextRequest(context, this)

        // TASK-904: sibling twin of the corrupt arm; the retry clears the
        // model load gate (the text-request failure downstream is expected
        // on the audio-only backend; the contract is the verdict is GONE).
        val error = result.exceptionOrNull()
        assertTrue("expected the sibling retry to clear the model load, got $error",
            error !is TranscriptionException.CorruptModelFiles &&
                error !is TranscriptionException.MissingModelFiles)
        assertFalse("the gutted turbo dir must be gone", turboDir.exists())
        assertTrue("the healthy sibling dir must stay", smallDir.exists())
        coVerify { preferencesManager.saveSherpaModelPath(BuiltInBackendIds.WHISPER, smallDir.absolutePath) }
        coVerify(exactly = 0) { preferencesManager.clearSherpaModelPath(any()) }
    }

    /**
     * TASK-1351 (coordinator condition a): while an update twin sits beside
     * the dir, the update lane owns it - the exact disk shape a kill during
     * the c1 moves leaves (a PARTIAL live dir: the moved files are gone
     * with no sidecar, so the load answers the typed missing verdict) or an
     * in-flight swap. The heal must DEFER: no deletion, no rebuild, no
     * re-download offer; the failure is the generic error and the twins
     * survive for the startup recovery to settle.
     */
    @Test
    fun `a missing-files heal defers while an update twin owns the dir`() = runTest {
        val dir = createTurboDirMissingDecoder()
        // The staging twin (an update in flight or a crash leftover): its
        // mere existence beside the live dir is the guard's whole input.
        val staging = File(dir.parentFile,
            com.antivocale.app.data.download.UpdateDirNames.stagingName(dir.name))
        staging.mkdirs()
        File(staging, "turbo-decoder-attn.int8.onnx").writeBytes(
            ByteArray(2048).also { it[0] = 0x08 })
        stubWhisperLoad(dir)
        delegateSetActiveBackendToRealBackend()

        val result = runTextRequest(createMockContext(), this)

        val error = result.exceptionOrNull()
        assertTrue("expected the deferral's generic error, got $error",
            error is TranscriptionException.ModelLoadError &&
                error !is TranscriptionException.MissingModelFiles)
        assertTrue("the message must say who owns the dir",
            error!!.message!!.contains("interrupted revision update"))
        // Nothing was deleted, nothing rebuilt: the partial live dir and
        // BOTH twins are exactly as the update left them.
        assertTrue("the live dir must survive the deferred heal", dir.exists())
        assertTrue("the staging twin must survive the deferred heal", staging.isDirectory)
        coVerify(exactly = 0) { preferencesManager.clearSherpaModelPath(any()) }
        coVerify(exactly = 0) { preferencesManager.saveSherpaModelPath(any(), any()) }
    }

}
