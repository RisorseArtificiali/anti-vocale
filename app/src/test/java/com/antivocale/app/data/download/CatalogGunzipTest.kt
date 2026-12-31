package com.antivocale.app.data.download

import com.antivocale.app.data.catalog.CatalogFile
import com.antivocale.app.data.catalog.CatalogGunzipTarget
import com.antivocale.app.data.catalog.CatalogSource
import com.antivocale.app.data.catalog.CatalogVariant
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * TASK-1409: the gz install's failure gates. A gz that decompresses
 * cleanly but is TRUNCATED (short of the pinned size) and one whose
 * unpacked bytes are DAMAGED (right size, wrong sha) must both fail the
 * install, because a damaged-but-loadable pack decodes wrong text with
 * no error at the engine (the 1408 spike's measured case). Pure JVM.
 */
class CatalogGunzipTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun gzOf(bytes: ByteArray, name: String): File {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        val f = tmp.newFile(name)
        f.writeBytes(out.toByteArray())
        return f
    }

    private fun sha(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun variant(target: CatalogGunzipTarget): CatalogVariant = CatalogVariant(
        name = "v",
        dirName = "tinyasr-test",
        estimatedSizeMB = 1,
        source = CatalogSource(kind = "url", template = "https://example.invalid/{file}"),
        files = listOf(CatalogFile(
            name = "pack.tzf.gz",
            sha256 = "0".repeat(64),
            gunzip = target)),
    )

    @Test
    fun `a healthy gz installs to the pinned name and is idempotent`() {
        val payload = "healthy pack bytes".repeat(100).toByteArray()
        val dir = tmp.newFolder()
        gzOf(payload, "pack.tzf.gz").let { it.renameTo(File(dir, it.name)) }
        val target = CatalogGunzipTarget("pack.tzf", sha(payload), payload.size.toLong())
        val v = variant(target)

        CatalogGunzip.install(dir, v)
        assertEquals(String(File(dir, "pack.tzf").readBytes()), String(payload))

        // Second run: the matching target is skipped, no temp litter.
        CatalogGunzip.install(dir, v)
        assertEquals(2, dir.listFiles()!!.size)  // the gz + the target
    }

    @Test
    fun `a truncated gz fails and leaves no target`() {
        val payload = "0123456789".repeat(50).toByteArray()
        val dir = tmp.newFolder()
        gzOf(payload, "pack.tzf.gz").let { it.renameTo(File(dir, it.name)) }
        // Pin MORE bytes than the gz carries: the truncation signature.
        val target = CatalogGunzipTarget("pack.tzf", sha(payload), payload.size.toLong() + 1)

        val failure = runCatching { CatalogGunzip.install(dir, variant(target)) }.exceptionOrNull()
        assertTrue("install must fail", failure is IllegalStateException)
        assertTrue(failure!!.message!!.contains("truncated or damaged"))
        assertFalse("no half-installed target", File(dir, "pack.tzf").exists())
        assertFalse("no temp litter", dir.listFiles()!!.any { it.name.endsWith(".tmp") })
    }

    @Test
    fun `a damaged unpacked payload fails the sha gate`() {
        val payload = "0123456789".repeat(50).toByteArray()
        val dir = tmp.newFolder()
        gzOf(payload, "pack.tzf.gz").let { it.renameTo(File(dir, it.name)) }
        // Right size, WRONG sha: the damaged-but-plausible class.
        val target = CatalogGunzipTarget("pack.tzf", sha("X".toByteArray()), payload.size.toLong())

        val failure = runCatching { CatalogGunzip.install(dir, variant(target)) }.exceptionOrNull()
        assertTrue("install must fail", failure is IllegalStateException)
        assertTrue(failure!!.message!!.contains("wrong bytes"))
        assertFalse(File(dir, "pack.tzf").exists())
    }

    @Test
    fun `a corrupt gz stream fails without a target`() {
        val dir = tmp.newFolder()
        File(dir, "pack.tzf.gz").writeBytes("this is not gzip at all".toByteArray())
        val target = CatalogGunzipTarget("pack.tzf", sha(ByteArray(0)), 0L + 1)

        val failure = runCatching { CatalogGunzip.install(dir, variant(target)) }.exceptionOrNull()
        assertTrue("install must fail", failure is IllegalStateException)
        assertFalse(File(dir, "pack.tzf").exists())
    }

    @Test
    fun `requiredFileNames speaks the unpacked vocabulary`() {
        val v = CatalogVariant(
            name = "v",
            dirName = "d",
            estimatedSizeMB = 1,
            source = CatalogSource(kind = "url", template = "https://e.invalid/{file}"),
            files = listOf(
                CatalogFile(name = "a.tzf.gz", sha256 = "0".repeat(64),
                    gunzip = CatalogGunzipTarget("a.tzf", "1".repeat(64), 10)),
                CatalogFile(name = "plain.bin", sha256 = "2".repeat(64))))
        assertEquals(listOf("a.tzf", "plain.bin"), CatalogGunzip.requiredFileNames(v))
    }
}
