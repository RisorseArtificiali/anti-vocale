package com.antivocale.app.data

import com.antivocale.app.testing.attachBundledCatalog
import com.antivocale.app.testing.mockStrContext
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.LlmTranscriptionBackend
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * TASK-1164 slice 2: the startup Cohere identity carry-over, pinned on both
 * sides of every boundary it guards. Arm 1: the interim's llm-id states
 * name a bundle under the cohere storage tree and become the keyed pair.
 * Arm 2: a cohere id with a cohere-named generic residue clears only the
 * residue. Arm 3 (the pre-suite review's common case): the interim
 * completion wrote the generic slot regardless of the ACTIVE backend, so a
 * user on any other model gets the keyed copy without losing their
 * selection. GEMMA paths never map and stay untouched (the "what could go
 * wrong" item 3 of the design note); the FLAT hand-copied layout maps
 * nothing and stays on the llm id (review F1: no shipped writer ever
 * produced it, and the storage root would make the load's walk resolve an
 * arbitrary bundle); and a second run after a carry-over is a no-op (the
 * every-start predicate converges).
 */
class CohereIdentityCarryOverTest {

    private val filesRoot = Files.createTempDirectory("cohere-carry-over").toFile()
    private val context = mockStrContext(filesRoot)
    private lateinit var prefs: FakePreferencesManager
    private val carryOver get() = CohereIdentityCarryOver(prefs)

    private val entry get() = com.antivocale.app.data.catalog.BundledCatalog
        .byId(BuiltInBackendIds.COHERE_TRANSCRIBE)!!
    private val variant get() = entry.variants.first { it.name == "nano-it" }

    @Before
    fun setup() {
        attachBundledCatalog(context)
        prefs = FakePreferencesManager()
    }

    @After
    fun teardown() {
        filesRoot.deleteRecursively()
    }

    /** The interim Models-tab state: the bundle FILE inside the variant dir. */
    private fun nestedBundleFile(): File {
        val dir = File(File(filesRoot, entry.storageDir!!), variant.dirName).apply { mkdirs() }
        return File(dir, variant.files.first().name).apply { writeText("carry-over fixture") }
    }

    @Test
    fun `an llm id with the cohere bundle file becomes the keyed pair`() = runTest {
        val bundle = nestedBundleFile()
        prefs._transcriptionBackend.value = LlmTranscriptionBackend.BACKEND_ID
        prefs._modelPath.value = bundle.absolutePath

        assertEquals(true, carryOver.carryOverIfNeeded())

        assertEquals("the keyed lane receives the variant DIRECTORY",
            bundle.parentFile!!.absolutePath,
            prefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value)
        assertEquals(BuiltInBackendIds.COHERE_TRANSCRIBE, prefs._transcriptionBackend.value)
        assertNull("the generic slot is cleared", prefs._modelPath.value)
    }

    @Test
    fun `an llm id with the 1_19x dir-shaped generic value carries the dir itself over`() = runTest {
        // The TASK-1241 completion bug stored the variant DIRECTORY in the
        // generic slot; the value already IS the keyed directory.
        val dir = nestedBundleFile().parentFile!!
        prefs._transcriptionBackend.value = LlmTranscriptionBackend.BACKEND_ID
        prefs._modelPath.value = dir.absolutePath

        assertEquals(true, carryOver.carryOverIfNeeded())

        assertEquals(dir.absolutePath,
            prefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value)
        assertEquals(BuiltInBackendIds.COHERE_TRANSCRIBE, prefs._transcriptionBackend.value)
        assertNull(prefs._modelPath.value)
    }

    @Test
    fun `a flat hand-copied bundle stays on the llm id`() = runTest {
        // Pre-suite review F1: no shipped writer ever produced a flat
        // cohere generic path, and carrying one would point the keyed lane
        // at the storage ROOT, where the load's recursive walk resolves an
        // arbitrary bundle among several. The state maps nothing here and
        // keeps loading through the slice-1 probe lane.
        val flat = File(File(filesRoot, entry.storageDir!!), variant.files.first().name)
            .apply { parentFile!!.mkdirs(); writeText("flat fixture") }
        prefs._transcriptionBackend.value = LlmTranscriptionBackend.BACKEND_ID
        prefs._modelPath.value = flat.absolutePath

        assertEquals(false, carryOver.carryOverIfNeeded())

        assertEquals(LlmTranscriptionBackend.BACKEND_ID, prefs._transcriptionBackend.value)
        assertEquals(flat.absolutePath, prefs._modelPath.value)
        assertNull(prefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value)
    }

    @Test
    fun `a gemma path under a gemma lane is untouched in every slot`() = runTest {
        val gemmaDir = File(filesRoot, "models/gemma-variant").apply { mkdirs() }
        val gemmaBundle = File(gemmaDir, "gemma.litertlm").apply { writeText("gemma fixture") }
        prefs._transcriptionBackend.value = LlmTranscriptionBackend.BACKEND_ID
        prefs._modelPath.value = gemmaBundle.absolutePath

        assertEquals(false, carryOver.carryOverIfNeeded())

        assertEquals(LlmTranscriptionBackend.BACKEND_ID, prefs._transcriptionBackend.value)
        assertEquals(gemmaBundle.absolutePath, prefs._modelPath.value)
        assertNull(prefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value)
    }

    @Test
    fun `a hand-copied non-variant name inside the cohere tree stays on the llm id`() = runTest {
        // The accepted out-of-scope class: no declared variant matches, so
        // the predicate maps nothing and the state keeps the llm id (the
        // slice-1 header probe still routes its loads).
        val stray = File(File(filesRoot, "${entry.storageDir}/hand-copied"), "bundle.litertlm")
            .apply { parentFile!!.mkdirs(); writeText("stray fixture") }
        prefs._transcriptionBackend.value = LlmTranscriptionBackend.BACKEND_ID
        prefs._modelPath.value = stray.absolutePath

        assertEquals(false, carryOver.carryOverIfNeeded())

        assertEquals(LlmTranscriptionBackend.BACKEND_ID, prefs._transcriptionBackend.value)
        assertEquals(stray.absolutePath, prefs._modelPath.value)
        assertNull(prefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value)
    }

    @Test
    fun `the residue arm clears a cohere-named generic slot behind the cohere id`() = runTest {
        // The interim shortcut door wrote the keyed pair without clearing
        // what an older build's completion had left in the generic slot.
        val keyedDir = nestedBundleFile().parentFile!!
        prefs._transcriptionBackend.value = BuiltInBackendIds.COHERE_TRANSCRIBE
        prefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value = keyedDir.absolutePath
        prefs._modelPath.value = File(keyedDir, variant.files.first().name).absolutePath

        assertEquals(true, carryOver.carryOverIfNeeded())

        assertNull("only the residue goes", prefs._modelPath.value)
        assertEquals("the keyed pair stays",
            keyedDir.absolutePath, prefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value)
        assertEquals(BuiltInBackendIds.COHERE_TRANSCRIBE, prefs._transcriptionBackend.value)
    }

    @Test
    fun `the residue arm leaves a gemma generic slot alone behind the cohere id`() = runTest {
        val keyedDir = nestedBundleFile().parentFile!!
        val gemmaBundle = File(filesRoot, "models/gemma.litertlm")
            .apply { parentFile!!.mkdirs(); writeText("gemma") }
        prefs._transcriptionBackend.value = BuiltInBackendIds.COHERE_TRANSCRIBE
        prefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value = keyedDir.absolutePath
        prefs._modelPath.value = gemmaBundle.absolutePath

        assertEquals(false, carryOver.carryOverIfNeeded())

        assertEquals("a gemma path never maps, so nothing is cleared",
            gemmaBundle.absolutePath, prefs._modelPath.value)
    }

    @Test
    fun `a second run after a carry-over is a no-op`() = runTest {
        val bundle = nestedBundleFile()
        prefs._transcriptionBackend.value = LlmTranscriptionBackend.BACKEND_ID
        prefs._modelPath.value = bundle.absolutePath

        assertEquals(true, carryOver.carryOverIfNeeded())
        assertEquals(false, carryOver.carryOverIfNeeded())

        assertEquals(bundle.parentFile!!.absolutePath,
            prefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value)
        assertEquals(BuiltInBackendIds.COHERE_TRANSCRIBE, prefs._transcriptionBackend.value)
        assertNull(prefs._modelPath.value)
    }

    @Test
    fun `arm 3 gives a parakeet user the keyed copy and frees the gemma slot`() = runTest {
        // Pre-suite review F3, the COMMON case: the interim completion
        // wrote the generic slot regardless of the ACTIVE backend, so a
        // user who downloaded Cohere while using another model holds the
        // bundle in the GEMMA lane with no keyed copy. The keyed lane
        // receives the variant directory, the generic slot is freed, and
        // the user's active backend id is untouched.
        val bundle = nestedBundleFile()
        prefs._transcriptionBackend.value = BuiltInBackendIds.PARAKEET
        prefs._modelPath.value = bundle.absolutePath

        assertEquals(true, carryOver.carryOverIfNeeded())

        assertEquals("the active backend id is untouched",
            BuiltInBackendIds.PARAKEET, prefs._transcriptionBackend.value)
        assertEquals("the keyed lane receives the variant directory",
            bundle.parentFile!!.absolutePath,
            prefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value)
        assertNull("the gemma slot is freed", prefs._modelPath.value)
    }

    @Test
    fun `arm 3 never overwrites an existing keyed pick`() = runTest {
        // The keyed lane already names the user's own pick (the realistic
        // shape: a shortcut activation, then switching back to another
        // model, with an older build's completion residue still in the
        // generic slot): it wins over the residue, and only the generic
        // slot is cleared.
        val bundle = nestedBundleFile()
        // Under filesRoot so the class teardown covers it (the simplify
        // round's efficiency pass: a temp dir outside filesRoot leaked per
        // run).
        val existingPick = File(filesRoot, "cohere-existing-pick").apply { mkdirs() }
        prefs._transcriptionBackend.value = BuiltInBackendIds.PARAKEET
        prefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value = existingPick.absolutePath
        prefs._modelPath.value = bundle.absolutePath

        assertEquals(true, carryOver.carryOverIfNeeded())

        assertEquals("an existing keyed pick is never overwritten",
            existingPick.absolutePath,
            prefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value)
        assertEquals(BuiltInBackendIds.PARAKEET, prefs._transcriptionBackend.value)
        assertNull(prefs._modelPath.value)
    }

    @Test
    fun `arm 3 leaves a parakeet user with a gemma generic slot untouched`() = runTest {
        val gemmaBundle = File(filesRoot, "models/gemma.litertlm")
            .apply { parentFile!!.mkdirs(); writeText("gemma fixture") }
        prefs._transcriptionBackend.value = BuiltInBackendIds.PARAKEET
        prefs._modelPath.value = gemmaBundle.absolutePath

        assertEquals(false, carryOver.carryOverIfNeeded())

        assertEquals(BuiltInBackendIds.PARAKEET, prefs._transcriptionBackend.value)
        assertEquals("a gemma path never maps, so nothing is cleared",
            gemmaBundle.absolutePath, prefs._modelPath.value)
        assertNull(prefs._sherpaModelPath(BuiltInBackendIds.COHERE_TRANSCRIBE).value)
    }
}
