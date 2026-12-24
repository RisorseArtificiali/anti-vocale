package com.antivocale.app.data.catalog

import com.antivocale.app.transcription.cleanOrphanedModelDirs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * TASK-1223: the frozen retired-names contract. The gemma-3n variants left
 * the bundled catalog in 1.20.0; these literals are what keeps their
 * installed copies alive forever. APPEND-ONLY: a name here is never removed.
 * The set-equality pins make any change to the literals go red, and the
 * behavioral guard proves the cleaner honors the unioned valid set.
 */
class RetiredModelDirsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun dirWithFile(parent: File, name: String, size: Int = 16): File =
        File(parent, name).apply {
            mkdirs()
            File(this, "payload.bin").writeBytes(ByteArray(size))
        }

    @Test
    fun `the retired dir-name set is exactly the frozen literals`() {
        assertEquals(
            setOf("gemma-3n-e2b", "gemma-3n-e4b"),
            RetiredModelDirs.retiredDirNames,
        )
    }

    @Test
    fun `the retired flat-file set is exactly the frozen literals`() {
        assertEquals(
            setOf("gemma-3n-E2B-it-int4.litertlm", "gemma-3n-E4B-it-int4.litertlm"),
            RetiredModelDirs.retiredFileNames,
        )
    }

    @Test
    fun `the cleaner with the unioned valid set never deletes a retired dir`() {
        val storage = tmp.newFolder("models")
        val retired = dirWithFile(storage, "gemma-3n-e2b")
        val live = dirWithFile(storage, "gemma-4-e2b")
        val unknown = dirWithFile(storage, "superseded-old-variant", 32)

        val valid = setOf("gemma-4-e2b") + RetiredModelDirs.retiredDirNames
        val reclaimed = cleanOrphanedModelDirs(storage, valid)

        assertTrue(retired.exists())
        assertTrue(live.exists())
        assertFalse(unknown.exists())
        assertEquals(32L, reclaimed)
    }

    @Test
    fun `scan finds a retired directory and a flat file with their sizes`() {
        val models = tmp.newFolder("models")
        val dir = dirWithFile(models, "gemma-3n-e2b", 16)
        val flat = File(models, "gemma-3n-E4B-it-int4.litertlm").apply {
            writeBytes(ByteArray(32))
        }
        // Non-retired neighbors must never appear.
        dirWithFile(models, "gemma-4-e2b")
        File(models, "gemma-4-E2B-it.litertlm").writeBytes(ByteArray(8))

        val found = RetiredModelDirs.scan(models)

        assertEquals(
            setOf(
                RetiredModelDirs.RetiredArtifact(
                    "gemma-3n-e2b", "Gemma 3n E2B", isDirectory = true, sizeBytes = 16L),
                RetiredModelDirs.RetiredArtifact(
                    "gemma-3n-E4B-it-int4.litertlm", "Gemma 3n E4B",
                    isDirectory = false, sizeBytes = 32L),
            ),
            found.toSet(),
        )
        assertTrue(dir.exists() && flat.exists())
    }

    @Test
    fun `scan on a missing or empty models dir answers empty`() {
        assertTrue(RetiredModelDirs.scan(File(tmp.newFolder(), "nope")).isEmpty())
        assertTrue(RetiredModelDirs.scan(tmp.newFolder("empty")).isEmpty())
    }

    @Test
    fun `the notice posts only while artifacts exist and no decision is recorded`() {
        val artifact = listOf(
            RetiredModelDirs.RetiredArtifact("gemma-3n-e2b", "Gemma 3n E2B", true, 1L))
        assertTrue(RetiredModelDirs.shouldPostNotice(artifact, null))
        // The recorded choice is the one-time anchor: keep AND free both
        // suppress forever.
        assertFalse(RetiredModelDirs.shouldPostNotice(artifact, "keep"))
        assertFalse(RetiredModelDirs.shouldPostNotice(artifact, "free"))
        // Nothing found: never post, decided or not.
        assertFalse(RetiredModelDirs.shouldPostNotice(emptyList(), null))
    }
}
