package com.antivocale.app.data.download

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * TASK-986: the pin-override channel's pure pieces - parser, verdict,
 * fallback lookup, heal-store round trip, fetch-once semantics (the fetch
 * is injected; runTest drives it; the store lives in a temp dir).
 */
class PinOverridesTest {

    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)
    private val shaC = "c".repeat(64)

    /** The heal-store file names, mirroring PinHeals' STORE_FILE and its
     *  tmp derivation so the rename forcing seeds the real sibling. */
    private val healStoreName = "pin-heals.json"
    private val healTmpName = "$healStoreName.tmp"

    private fun entry(key: String, hash: String): JSONObject =
        JSONObject()
            .put("dir", key.substringBefore('/'))
            .put("file", key.substringAfter('/'))
            .put("acceptableHashes", JSONArray().put(hash))

    private fun body(vararg entries: Pair<String, String>): String =
        JSONObject().put(
            "overrides",
            JSONArray().apply { for ((key, hash) in entries) put(entry(key, hash)) },
        ).toString()

    @Test
    fun `parse accepts well-formed overrides and skips malformed ones`() {
        PinOverrides.cache = PinOverrides.parse(body("dir-a/encoder.onnx" to shaA))
        assertEquals(1, PinOverrides.cache?.size)
        val o = PinOverrides.cache!!.values.first()
        assertEquals("dir-a", o.dir)
        assertEquals("encoder.onnx", o.file)
        assertEquals(listOf(shaA), o.acceptableHashes)
        assertNull(o.fallbackUrl)
        PinOverrides.cache = null
    }

    @Test
    fun `parse rejects non-hex hashes and empty keys`() {
        val json = JSONArray()
            .put(JSONObject().put("dir", "d").put("file", "f")
                .put("acceptableHashes", JSONArray().put("nope")))
            .put(JSONObject().put("dir", "").put("file", "f")
                .put("acceptableHashes", JSONArray().put(shaA)))
            .put(JSONObject().put("dir", "d2").put("file", "")
                .put("acceptableHashes", JSONArray().put(shaA)))
        assertTrue(PinOverrides.parse(JSONObject().put("overrides", json).toString()).isEmpty())
    }

    @Test
    fun `verdict accepts only the published hash for that dir and file`() {
        PinOverrides.cache = PinOverrides.parse(body("d/f" to shaA))
        assertTrue(PinOverrides.verdictFor("d", "f", shaA))
        assertFalse(PinOverrides.verdictFor("d", "f", shaB))
        assertFalse(PinOverrides.verdictFor("d", "other", shaA))
        assertFalse(PinOverrides.verdictFor("other", "f", shaA))
        PinOverrides.cache = null
        assertFalse("no cache = no verdict (the not-wired headless behavior)",
            PinOverrides.verdictFor("d", "f", shaA))
    }

    @Test
    fun `fallbackFor serves the listed file only`() {
        PinOverrides.cache = PinOverrides.parse(
            org.json.JSONObject().put(
                "overrides",
                JSONArray()
                    .put(entry("d/f", shaA).put("fallbackUrl", "https://mirror.example/d/f"))
                    .put(entry("d/other", shaB)),
            ).toString(),
        )
        assertEquals("https://mirror.example/d/f", PinOverrides.fallbackFor("d", "f"))
        assertNull(PinOverrides.fallbackFor("d", "other"))
        assertNull(PinOverrides.fallbackFor("x", "f"))
        PinOverrides.cache = null
    }

    @Test
    fun `heal store round trips and overlays the catalog pins`() {
        val dir = tmp.newFolder("store")
        PinHeals.init(dir)
        assertNull(PinHeals.healed("d", "f"))
        PinHeals.recordHeal("d", "f", shaA)
        assertEquals(shaA, PinHeals.healed("d", "f"))
        // Re-init from the same dir: the heal PERSISTS (process restart).
        PinHeals.init(dir)
        assertEquals(shaA, PinHeals.healed("d", "f"))
        // The load-time overlay: healed REPLACES catalog, others untouched.
        val overlay = PinHeals.overlay("d", mapOf("f" to shaB, "g" to shaC))
        assertEquals("healed replaces catalog", shaA, overlay["f"])
        assertEquals("untouched files pass through", shaC, overlay["g"])
        // A different dir does not inherit the heal.
        assertEquals(shaB, PinHeals.overlay("other", mapOf("f" to shaB))["f"])
    }

    /**
     * TASK-1389 AC#1/#2: a refused rename must leave the live healed-pins
     * file byte-identical (never the torn in-place rewrite), report the
     * failure to the caller, and keep the in-memory map ahead; the
     * leftover tmp stays inert because a re-init reads the live file,
     * never the tmp.
     *
     * The rename forcing is TASK-1361's: seeding the tmp sibling lets the
     * write truncate it (truncating an existing file needs no directory
     * write), while renaming or deleting entries in a read-only directory
     * fails. The forcing relies on POSIX owner-permission enforcement, so
     * it holds under the local and CI runners (non-root JVMs) but would
     * not under a root JVM.
     */
    @Test
    fun `a refused rename never rewrites the live heal store in place`() {
        val filesDir = tmp.newFolder()
        PinHeals.resetForTest(filesDir)
        assertTrue(PinHeals.recordHeal("d", "f", shaA))
        val store = File(filesDir, healStoreName)
        val before = store.readBytes()

        File(filesDir, healTmpName).writeText("")
        filesDir.setWritable(false)
        try {
            assertFalse(PinHeals.recordHeal("d", "f", shaB))
        } finally {
            filesDir.setWritable(true)
        }

        // The live file was never opened for writing.
        assertTrue(store.readBytes().contentEquals(before))
        // The in-memory map stays ahead: this process still sees the heal.
        assertEquals(shaB, PinHeals.healed("d", "f"))
        // The surviving tmp holds the refused payload: the tmp WRITE
        // succeeded and it is the rename the storage refused (a tmp that
        // never landed would still hold the empty seed), the arm
        // discriminator.
        assertEquals(shaB, JSONObject(File(filesDir, healTmpName).readText()).optString("d/f"))

        // The refused write left the tmp behind (the read-only directory
        // blocks even the best-effort delete); a re-init reads the live
        // file, not the tmp, so only the heal that landed survives.
        PinHeals.resetForTest(filesDir)
        assertEquals(shaA, PinHeals.healed("d", "f"))
        assertTrue(File(filesDir, healTmpName).isFile)
    }

    /**
     * TASK-1389 AC#2 tail: the whole-map retry clause of the recordHeal
     * contract. After a refused write the memory-ahead map lands whole on
     * the next success: the refused heal itself plus the new one (a
     * persist that shipped only the delta would lose the refused row).
     */
    @Test
    fun `after a refused rename the next successful heal retries the whole map`() {
        val filesDir = tmp.newFolder()
        PinHeals.resetForTest(filesDir)
        assertTrue(PinHeals.recordHeal("d", "f", shaA))

        File(filesDir, healTmpName).writeText("")
        filesDir.setWritable(false)
        try {
            assertFalse(PinHeals.recordHeal("d", "f", shaB))
        } finally {
            filesDir.setWritable(true)
        }

        assertTrue(PinHeals.recordHeal("d", "g", shaC))
        PinHeals.resetForTest(filesDir)
        assertEquals(shaB, PinHeals.healed("d", "f"))
        assertEquals(shaC, PinHeals.healed("d", "g"))
    }

    /** TASK-1389 AC#3: init's corrupt-file degradation to empty stays,
     *  and the next successful heal rewrites the store as parseable JSON. */
    @Test
    fun `a corrupt heal store degrades to empty and the next heal rewrites it`() {
        val filesDir = tmp.newFolder()
        File(filesDir, healStoreName).writeText("{ not json")
        PinHeals.resetForTest(filesDir)

        assertNull(PinHeals.healed("d", "f"))
        assertTrue(PinHeals.recordHeal("d", "f", shaA))
        assertEquals(shaA, PinHeals.healed("d", "f"))
        // The rewrite landed as parseable JSON (a re-init reads it back).
        PinHeals.resetForTest(filesDir)
        assertEquals(shaA, PinHeals.healed("d", "f"))
    }

    @Test
    fun `fetch success feeds verdicts and is cache-backed`() = runTest {
        var fetches = 0
        PinOverrides.fetcher = { fetches++; body("d/f" to shaA) }
        PinOverrides.cache = null
        PinOverrides.onDemand()
        assertEquals(1, fetches)
        assertTrue(PinOverrides.verdictFor("d", "f", shaA))
        PinOverrides.onDemand()
        assertEquals("the cache backs repeat consultations", 1, fetches)
    }

    @Test
    fun `fetch failure degrades to no channel without refetch loops`() = runTest {
        var fetches = 0
        PinOverrides.fetcher = { fetches++; null }
        PinOverrides.cache = null
        PinOverrides.onDemand()
        assertEquals(1, fetches)
        assertFalse("an unfetchable channel yields no verdict", PinOverrides.verdictFor("d", "f", shaA))
        PinOverrides.onDemand()
        assertEquals("no refetch loop on the degraded channel", 1, fetches)
    }

    /**
     * TASK-1311 AC#2 pin: a failed fetch deliberately degrades to the
     * bundled seed (the KDoc contract), but a CANCELLED consultation is
     * not a failed fetch. The old fold cached the bundled seed under the
     * mutex, degrading the whole process's pin channel for its remaining
     * life; the cancellation now propagates and the next consultation
     * fetches for real.
     */
    @Test
    fun `a cancellation during the fetch propagates instead of caching the bundled seed`() {
        PinOverrides.fetcher = { throw CancellationException("scope cancelled mid-fetch") }
        PinOverrides.cache = null
        try {
            assertThrows(CancellationException::class.java) {
                runBlocking { PinOverrides.onDemand() }
            }
            assertNull("the cancelled consultation leaves no poisoned cache", PinOverrides.cache)
        } finally {
            PinOverrides.fetcher = null
        }
    }

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun isolate() {
        // PinHeals is process-wide: every test roots it at a fresh empty
        // store so test order cannot change verdicts (the not-wired and
        // fetch tests must see NO heals).
        PinHeals.resetForTest(tmp.newFolder("heals"))
    }
}
