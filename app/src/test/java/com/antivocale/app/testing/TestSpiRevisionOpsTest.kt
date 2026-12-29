package com.antivocale.app.testing

import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.ui.components.RevisionNoticeUi
import com.antivocale.app.ui.viewmodel.RevisionNoticesState
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * TASK-1346: the revision-plant op's own contract (op=revision_plant /
 * op=revision_state), the device-leg seeder for the TASK-1226 update flow.
 *
 * What these pin, all through the public handle() surface the debug receiver
 * drives:
 * - the plant writes EXACTLY the gesture's Available notice (same holder the
 *   ModelViewModel exposes, same Drift shape, the size falling back to the
 *   catalog pin exactly as probeVariant derives it) and nothing else: no
 *   acceptance records, no staging twin, no service dispatch;
 * - every guard answers its own error envelope and never a hollow ok: unknown
 *   entry/variant (the shared validateCatalogVariant envelope), a variant that
 *   is not installed, an unknown file name, a malformed or missing sha256, a
 *   malformed size, a plant over an in-flight update, and the unwired-holder
 *   seam under the shared unit fakes;
 * - the read arm renders none/available/in_progress/failed with the drifted
 *   files and the honest failure message.
 *
 * The emulator leg (offer render, Aggiorna tap, verify-failed with
 * Riprova/Mantieni, the successful swap) is av-fable's, deliberately not
 * driven here.
 */
class TestSpiRevisionOpsTest {

    private val root = Files.createTempDirectory("spi-revision").toFile()
    private val mockContext = mockStrContext(root)

    private lateinit var fake: FakePreferencesManager
    private val holder = RevisionNoticesState()

    private val entryId = "sherpa-onnx"
    private val variantName = "smoothquant"
    private val noticeKey = RevisionNoticeUi.key(entryId, variantName)
    private val sha = "a".repeat(64)

    @Before
    fun setUp() {
        fake = FakePreferencesManager()
        attachBundledCatalog(mockContext)
    }

    /** The ops engine with the holder seam wired, as the debug receiver does. */
    private fun ops(wired: Boolean = true): TestSpiOps =
        TestSpiOps(fake, ExternalModelStore(fake), FailLoudExternalImporter,
            appContext = mockContext,
            revisionNotices = if (wired) holder else null)

    /** A fake install of the smoothquant variant under its storage root. */
    private fun seedInstalled() {
        File(File(root, "parakeet-tdt"), "parakeet-tdt-0.6b-v3-smoothquant").mkdirs()
    }

    private suspend fun plant(
        entry: String? = entryId,
        variant: String? = variantName,
        file: String? = "encoder.int8.onnx",
        sha256: String? = sha,
        size: String? = null,
    ): String = ops().handle(
        "revision_plant", key = file, value = variant, entry = entry,
        sha256 = sha256, size = size)

    private suspend fun readState(
        entry: String? = entryId,
        variant: String? = variantName,
    ): String = ops().handle("revision_state", value = variant, entry = entry)

    @Test
    fun `plant answers the ack and normalizes the sha`() = runTest {
        seedInstalled()
        val json = JSONObject(plant(sha256 = sha.uppercase()))
        assertTrue("expected the planted ack, got $json", json.optBoolean("planted"))
        assertFalse(json.has("error"))
        assertEquals(entryId, json.getString("entry"))
        assertEquals(variantName, json.getString("variant"))
        assertEquals("encoder.int8.onnx", json.getString("file"))
        assertEquals(sha, json.getString("sha256"))
        // The gesture's own write, byte for byte: an Available notice whose
        // single Drift carries the normalized sha.
        assertEquals(
            RevisionNoticeUi.Available(
                mapOf("encoder.int8.onnx" to RevisionNoticeUi.Drift(sha, null)), null),
            holder.notices.value[noticeKey])
    }

    @Test
    fun `plant with an explicit size carries it into the offer and the drift`() = runTest {
        seedInstalled()
        val json = JSONObject(plant(size = "123456"))
        assertEquals(123456L, json.getLong("sizeBytes"))
        assertEquals(
            RevisionNoticeUi.Available(
                mapOf("encoder.int8.onnx" to RevisionNoticeUi.Drift(sha, 123456L)), 123456L),
            holder.notices.value[noticeKey])
    }

    @Test
    fun `plant without a size falls back to the catalog pin then the no-size offer`() = runTest {
        seedInstalled()
        // The smoothquant pins carry no size in the catalog, so the production
        // derivation (remote size ?: pinned size) answers null: the offer
        // renders the no-size string, never a fabricated figure.
        val json = JSONObject(plant())
        assertTrue(json.isNull("sizeBytes"))
        assertNull((holder.notices.value[noticeKey] as RevisionNoticeUi.Available).sizeBytes)
    }

    @Test
    fun `read arm reflects the planted offer`() = runTest {
        seedInstalled()
        plant(size = "42")
        val json = JSONObject(readState())
        assertEquals("available", json.getString("state"))
        assertEquals(42L, json.getLong("sizeBytes"))
        val drifted = json.getJSONArray("drifted")
        assertEquals(1, drifted.length())
        assertEquals("encoder.int8.onnx", drifted.getJSONObject(0).getString("file"))
        assertEquals(sha, drifted.getJSONObject(0).getString("sha256"))
        assertEquals(42L, drifted.getJSONObject(0).getLong("sizeBytes"))
    }

    @Test
    fun `read arm answers none for a clean variant with the uniform shape`() = runTest {
        seedInstalled()
        val json = JSONObject(readState(variant = "stock-int8"))
        assertEquals("none", json.getString("state"))
        // The shape is uniform across states: a device script may index
        // either key without checking state first.
        assertTrue(json.isNull("sizeBytes"))
        assertEquals(0, json.getJSONArray("drifted").length())
    }

    @Test
    fun `read arm renders in_progress and failed with the honest message`() = runTest {
        seedInstalled()
        val drifted = mapOf("encoder.int8.onnx" to RevisionNoticeUi.Drift(sha, 7L))
        holder.notices.value = mapOf(
            RevisionNoticeUi.key(entryId, "stock-int8") to
                RevisionNoticeUi.InProgress(drifted, 7L),
            noticeKey to RevisionNoticeUi.Failed(drifted, 7L, "verify failed"))
        val inProgress = JSONObject(readState(variant = "stock-int8"))
        assertEquals("in_progress", inProgress.getString("state"))
        val failed = JSONObject(readState())
        assertEquals("failed", failed.getString("state"))
        assertEquals("verify failed", failed.getString("message"))
    }

    @Test
    fun `unknown entry refuses with the shared envelope and writes nothing`() = runTest {
        seedInstalled()
        val json = JSONObject(plant(entry = "nope"))
        assertEquals("unknown catalog entry 'nope'", json.getString("error"))
        assertTrue(holder.notices.value.isEmpty())
    }

    @Test
    fun `unknown variant refuses with the shared envelope`() = runTest {
        seedInstalled()
        val json = JSONObject(plant(variant = "zzz"))
        assertEquals("entry 'sherpa-onnx' has no variant 'zzz'", json.getString("error"))
        assertTrue(holder.notices.value.isEmpty())
    }

    @Test
    fun `variant that is not installed refuses`() = runTest {
        // smoothquant stays unseeded: its dir does not exist.
        val json = JSONObject(plant())
        assertTrue(json.getString("error").contains("not installed"))
        assertTrue(holder.notices.value.isEmpty())
    }

    @Test
    fun `malformed sha refuses without writing`() = runTest {
        seedInstalled()
        for (bad in listOf(sha.substring(1), "z".repeat(64), "0x" + sha.substring(2))) {
            val json = JSONObject(plant(sha256 = bad))
            assertTrue("expected the malformed-sha refusal for '$bad', got $json",
                json.getString("error").contains("malformed sha256"))
            assertTrue(holder.notices.value.isEmpty())
        }
    }

    @Test
    fun `missing file or sha answers the usage envelope`() = runTest {
        seedInstalled()
        for (json in listOf(JSONObject(plant(file = null)), JSONObject(plant(sha256 = null)))) {
            assertTrue(json.getString("error").contains("usage: op=revision_plant"))
            assertTrue(holder.notices.value.isEmpty())
        }
    }

    @Test
    fun `unknown file name refuses`() = runTest {
        seedInstalled()
        val json = JSONObject(plant(file = "nope.onnx"))
        assertTrue(json.getString("error").contains("no catalog file 'nope.onnx'"))
        assertTrue(holder.notices.value.isEmpty())
    }

    @Test
    fun `malformed and non-positive sizes refuse`() = runTest {
        seedInstalled()
        for (bad in listOf("abc", "-5", "0")) {
            val json = JSONObject(plant(size = bad))
            assertTrue("expected the size refusal for '$bad', got $json",
                json.getString("error").contains("malformed size"))
            assertTrue(holder.notices.value.isEmpty())
        }
    }

    @Test
    fun `planting over an in-flight update refuses`() = runTest {
        seedInstalled()
        holder.notices.value = mapOf(noticeKey to RevisionNoticeUi.InProgress(
            mapOf("encoder.int8.onnx" to RevisionNoticeUi.Drift(sha, null)), null))
        val json = JSONObject(plant())
        assertTrue(json.getString("error").contains("in flight"))
        // The in-flight notice survives untouched.
        assertTrue(holder.notices.value[noticeKey] is RevisionNoticeUi.InProgress)
    }

    @Test
    fun `unwired holder answers the not-wired envelope`() = runTest {
        seedInstalled()
        val json = JSONObject(ops(wired = false).handle(
            "revision_plant", key = "encoder.int8.onnx", value = variantName,
            entry = entryId, sha256 = sha, size = null))
        assertTrue(json.getString("error").contains("not wired"))
        assertTrue(holder.notices.value.isEmpty())
    }
}
