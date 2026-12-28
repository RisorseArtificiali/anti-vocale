package com.antivocale.app.testing

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TASK-1315: the `dialog` op against the wired [DialogSpiBridge] handles.
 * The JVM suite wires FAKE lambdas (the import-bridge tests' convention):
 * it proves the op's routing, validation, envelope shapes and act
 * round-trips, never the real UI arms, which ride the emulator leg the
 * coordinator owns. Structural state only: which dialog, which arm, which
 * action; no transcript text ever crosses the bridge.
 */
@RunWith(AndroidJUnit4::class)
class TestSpiDialogOpsTest {

    private lateinit var fake: FakePreferencesManager
    private lateinit var ops: TestSpiOps
    private lateinit var context: Context


    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        fake = FakePreferencesManager()
        ops = TestSpiOps(fake, ExternalModelStore(fake), FailLoudExternalImporter, appContext = context)
    }

    @After
    fun tearDown() {
        DialogSpiBridge.resetForTest()
    }

    private suspend fun dialog(value: String?, entry: String? = null): JSONObject =
        JSONObject(ops.handle(TestSpiOps.OP_DIALOG, value = value, entry = entry))

    // ------------------------------------------------------------------
    // Validation arms
    // ------------------------------------------------------------------

    @Test
    fun `an unknown target answers the error naming the valid targets`() = runBlocking {
        val json = dialog("nonexistent_dialog")
        assertTrue("unknown target must be a loud error", json.has("error"))
        assertTrue(
            "the error must name the valid targets",
            json.getString("error").contains("long_audio_warning"))
        assertTrue(json.getString("error").contains("voices"))
    }

    @Test
    fun `a missing value answers the same target error`() = runBlocking {
        val json = dialog(null)
        assertTrue(json.has("error"))
        assertTrue(json.getString("error").contains("long_audio_warning"))
    }

    @Test
    fun `an unknown action for a known target answers the error naming that target's actions`() =
        runBlocking {
            val json = dialog("clear_history", entry = "explode")
            assertTrue(json.has("error"))
            val error = json.getString("error")
            assertTrue(error.contains("clear_history"))
            assertTrue("must name the target's own actions", error.contains("confirm"))
            assertTrue(error.contains("open"))
        }

    @Test
    fun `an unwired surface answers the not-wired envelope`() = runBlocking {
        val json = dialog("long_audio_warning")
        assertTrue(json.has("error"))
        assertTrue(json.getString("error").contains("not wired"))
        assertTrue("the History tab once convention must be named", json.getString("error").contains("History"))
    }

    // ------------------------------------------------------------------
    // long_audio_warning
    // ------------------------------------------------------------------

    @Test
    fun `long_audio_warning read answers the raised warning structurally`() = runBlocking {
        DialogSpiBridge.longAudio = { JSONObject().put("open", true).put("durationMinutes", 42) }
        val json = dialog("long_audio_warning")
        assertEquals("long_audio_warning", json.getString("target"))
        val state = json.getJSONObject("state")
        assertTrue(state.getBoolean("open"))
        assertEquals(42, state.getInt("durationMinutes"))
    }

    @Test
    fun `long_audio_warning read with nothing pending answers open false`() = runBlocking {
        DialogSpiBridge.longAudio = { JSONObject().put("open", false) }
        val json = dialog("long_audio_warning")
        assertFalse(json.getJSONObject("state").getBoolean("open"))
    }

    @Test
    fun `long_audio_warning confirm runs the wired confirm`() = runBlocking {
        var confirmed = 0
        DialogSpiBridge.longAudio = { JSONObject().put("open", true) }
        DialogSpiBridge.confirmLongAudio = { confirmed += 1; true }
        val json = dialog("long_audio_warning", entry = "confirm")
        assertEquals(1, confirmed)
        assertEquals("confirm", json.getString("action"))
    }

    @Test
    fun `long_audio_warning cancel runs the wired cancel`() = runBlocking {
        var cancelled = 0
        DialogSpiBridge.longAudio = { JSONObject().put("open", true) }
        DialogSpiBridge.cancelLongAudio = { cancelled += 1; true }
        dialog("long_audio_warning", entry = "cancel")
        assertEquals(1, cancelled)
    }

    @Test
    fun `long_audio_warning intake dispatches the browse intake on the staged path`() = runBlocking {
        var dispatchedPath: String? = null
        DialogSpiBridge.browseIntake = { _, path -> dispatchedPath = path }
        val json = dialog("long_audio_warning", entry = "intake:/data/local/tmp/long.opus")
        assertEquals("/data/local/tmp/long.opus", dispatchedPath)
        assertTrue(json.getBoolean("dispatched"))
    }

    // ------------------------------------------------------------------
    // duplicate_browse
    // ------------------------------------------------------------------

    @Test
    fun `duplicate_browse intake dispatches the browse intake and read answers the pending entry`() =
        runBlocking {
            var dispatchedPath: String? = null
            DialogSpiBridge.browseIntake = { _, path -> dispatchedPath = path }
            dialog("duplicate_browse", entry = "intake:/data/local/tmp/dup.opus")
            assertEquals("/data/local/tmp/dup.opus", dispatchedPath)

            DialogSpiBridge.browseDuplicate =
                { JSONObject().put("open", true).put("existingTaskId", "t-1").put("modelName", "parakeet") }
            val json = dialog("duplicate_browse")
            val state = json.getJSONObject("state")
            assertEquals("t-1", state.getString("existingTaskId"))
            assertEquals("parakeet", state.getString("modelName"))
        }

    @Test
    fun `duplicate_browse open and reprocess run the wired arms`() = runBlocking {
        var opened = 0
        var reprocessed = 0
        DialogSpiBridge.browseDuplicate = { JSONObject().put("open", true) }
        DialogSpiBridge.openBrowseDuplicate = { opened += 1; true }
        DialogSpiBridge.reprocessBrowseDuplicate = { reprocessed += 1; true }
        dialog("duplicate_browse", entry = "open")
        dialog("duplicate_browse", entry = "reprocess")
        assertEquals(1, opened)
        assertEquals(1, reprocessed)
    }

    // ------------------------------------------------------------------
    // duplicate_share
    // ------------------------------------------------------------------

    @Test
    fun `duplicate_share read lists the pending entries with no transcript content`() = runBlocking {
        DialogSpiBridge.shareDuplicate = {
            JSONArray().put(JSONObject().put("taskId", "s-1").put("existingTaskId", "t-9"))
        }
        val json = dialog("duplicate_share")
        val pending = json.getJSONArray("pending")
        assertEquals(1, pending.length())
        assertEquals("s-1", pending.getJSONObject(0).getString("taskId"))
        assertEquals("t-9", pending.getJSONObject(0).getString("existingTaskId"))
    }

    @Test
    fun `duplicate_share read with nothing pending answers an empty list`() = runBlocking {
        DialogSpiBridge.shareDuplicate = { JSONArray() }
        val json = dialog("duplicate_share")
        assertEquals(0, json.getJSONArray("pending").length())
    }

    @Test
    fun `duplicate_share open and reprocess address the pending taskId`() = runBlocking {
        var addressedBy: String? = null
        var reprocessedBy: String? = null
        DialogSpiBridge.shareDuplicate = { JSONArray() }
        DialogSpiBridge.openShareDuplicate = { taskId -> addressedBy = taskId; true }
        DialogSpiBridge.reprocessShareDuplicate = { taskId -> reprocessedBy = taskId; true }
        dialog("duplicate_share", entry = "open:s-2")
        dialog("duplicate_share", entry = "reprocess:s-2")
        assertEquals("s-2", addressedBy)
        assertEquals("s-2", reprocessedBy)
    }

    @Test
    fun `duplicate_share open without a taskId answers the error`() = runBlocking {
        DialogSpiBridge.shareDuplicate = { JSONArray() }
        val json = dialog("duplicate_share", entry = "open")
        assertTrue(json.has("error"))
        assertTrue(json.getString("error").contains("taskId"))
    }

    // ------------------------------------------------------------------
    // delete_confirm (both arms)
    // ------------------------------------------------------------------

    @Test
    fun `delete_confirm read names which arm is up`() = runBlocking {
        DialogSpiBridge.deleteConfirm = {
            JSONObject().put("open", true).put("arm", "blocked").put("entryId", "e-1")
                .put("variantName", "int8")
        }
        val json = dialog("delete_confirm")
        val state = json.getJSONObject("state")
        assertEquals("blocked", state.getString("arm"))
        assertEquals("e-1", state.getString("entryId"))
        assertEquals("int8", state.getString("variantName"))
    }

    @Test
    fun `delete_confirm open addresses entryId and variant`() = runBlocking {
        var entryId: String? = null
        var variant: String? = null
        DialogSpiBridge.openDeleteConfirm = { e, v -> entryId = e; variant = v; true }
        dialog("delete_confirm", entry = "open:sherpa-onnx/tdt")
        assertEquals("sherpa-onnx", entryId)
        assertEquals("tdt", variant)
    }

    @Test
    fun `delete_confirm open without entryId-slash-variant answers the error`() = runBlocking {
        val json = dialog("delete_confirm", entry = "open:sherpa-onnx")
        assertTrue(json.has("error"))
        assertTrue(json.getString("error").contains("variant"))
    }

    /**
     * REVIEW F2: an open whose handle found nothing (unknown entry id, or
     * an entry without that variant) must answer the error envelope like
     * every other action arm, never a hollow ok that names a dialog no
     * card would ever show.
     */
    @Test
    fun `delete_confirm open on a handle that found nothing answers the error envelope`() = runBlocking {
        DialogSpiBridge.openDeleteConfirm = { _, _ -> false }
        val json = dialog("delete_confirm", entry = "open:nonesiste/x")
        assertTrue("a miss must be a loud error", json.has("error"))
        assertFalse(json.has("action"))
    }

    @Test
    fun `delete_confirm open names the entry and variant in the miss error`() = runBlocking {
        DialogSpiBridge.openDeleteConfirm = { _, _ -> false }
        val json = dialog("delete_confirm", entry = "open:whisper/nope")
        assertTrue(json.has("error"))
        assertTrue("the error must name what was not found",
            json.getString("error").contains("whisper"))
        assertTrue(json.getString("error").contains("nope"))
    }

    @Test
    fun `delete_confirm confirm and cancel run the wired arms`() = runBlocking {
        var confirmed = 0
        var dismissed = 0
        DialogSpiBridge.confirmDelete = { confirmed += 1; true }
        DialogSpiBridge.dismissDelete = { dismissed += 1; true }
        dialog("delete_confirm", entry = "confirm")
        dialog("delete_confirm", entry = "cancel")
        assertEquals(1, confirmed)
        assertEquals(1, dismissed)
    }

    // ------------------------------------------------------------------
    // clear_history
    // ------------------------------------------------------------------

    @Test
    fun `clear_history read open confirm and cancel ride the wired handles`() = runBlocking {
        var opened = 0
        var confirmed = 0
        var cancelled = 0
        var renderOpen = false
        DialogSpiBridge.clearHistory = { JSONObject().put("open", renderOpen) }
        DialogSpiBridge.openClearHistory = { opened += 1; renderOpen = true; true }
        DialogSpiBridge.confirmClearHistory = { confirmed += 1; renderOpen = false; true }
        DialogSpiBridge.cancelClearHistory = { cancelled += 1; renderOpen = false; renderOpen }

        assertFalse(dialog("clear_history").getJSONObject("state").getBoolean("open"))
        dialog("clear_history", entry = "open")
        assertTrue(dialog("clear_history").getJSONObject("state").getBoolean("open"))
        dialog("clear_history", entry = "confirm")
        assertFalse(dialog("clear_history").getJSONObject("state").getBoolean("open"))
        dialog("clear_history", entry = "cancel")
        assertEquals(1, opened)
        assertEquals(1, confirmed)
        assertEquals(1, cancelled)
    }

    // ------------------------------------------------------------------
    // share_format
    // ------------------------------------------------------------------

    @Test
    fun `share_format open addresses the row and read answers the open row`() = runBlocking {
        var addressedRow: String? = null
        DialogSpiBridge.shareFormat = { JSONObject().put("open", true).put("taskId", "r-1") }
        DialogSpiBridge.openShareFormat = { taskId -> addressedRow = taskId; true }
        dialog("share_format", entry = "open:r-1")
        assertEquals("r-1", addressedRow)
        val json = dialog("share_format")
        assertEquals("r-1", json.getJSONObject("state").getString("taskId"))
    }

    /** REVIEW F1's honest miss: the error names the surface's own gate
     *  (the setting), not a phantom unknown-row claim. */
    @Test
    fun `share_format open on a refused gate names the precondition in the error`() = runBlocking {
        DialogSpiBridge.shareFormat = { JSONObject().put("open", false) }
        DialogSpiBridge.openShareFormat = { _ -> false }
        val json = dialog("share_format", entry = "open:r-9")
        assertTrue(json.has("error"))
        assertTrue("the miss must name the setting remedy",
            json.getString("error").contains("advanced_share_formats"))
    }

    /** REVIEW F1's voices twin: the error names the speaker-label gate. */
    @Test
    fun `voices open on a refused gate names the speaker-label precondition`() = runBlocking {
        DialogSpiBridge.voices = { JSONObject().put("open", false) }
        DialogSpiBridge.openVoices = { _ -> false }
        val json = dialog("voices", entry = "open:r-9")
        assertTrue(json.has("error"))
        assertTrue(json.getString("error").contains("speaker labels"))
    }

    @Test
    fun `share_format pick passes the format token to the wired closure`() = runBlocking {
        var picked: String? = null
        DialogSpiBridge.shareFormat = { JSONObject().put("open", true) }
        DialogSpiBridge.pickShareFormat = { format -> picked = format; true }
        val json = dialog("share_format", entry = "pick:SRT")
        assertEquals("SRT", picked)
        assertEquals("pick", json.getString("action"))
    }

    @Test
    fun `share_format pick with an unknown format answers the error naming the formats`() =
        runBlocking {
            DialogSpiBridge.shareFormat = { JSONObject().put("open", true) }
            val json = dialog("share_format", entry = "pick:DOCX")
            assertTrue(json.has("error"))
            assertTrue(json.getString("error").contains("SRT"))
        }

    @Test
    fun `share_format pick with no composed dialog answers the not-wired envelope`() = runBlocking {
        DialogSpiBridge.shareFormat = { JSONObject().put("open", false) }
        val json = dialog("share_format", entry = "pick:SRT")
        assertTrue(json.has("error"))
    }

    // ------------------------------------------------------------------
    // voices
    // ------------------------------------------------------------------

    @Test
    fun `voices pick validates the 1 to 6 range and runs the wired closure`() = runBlocking {
        var picked: Int? = null
        DialogSpiBridge.voices = { JSONObject().put("open", true) }
        DialogSpiBridge.pickVoices = { count -> picked = count; true }
        dialog("voices", entry = "pick:4")
        assertEquals(4, picked)
        val bad = dialog("voices", entry = "pick:9")
        assertTrue(bad.has("error"))
        assertTrue(bad.getString("error").contains("1..6"))
    }

    @Test
    fun `voices open addresses the row and cancel runs the wired cancel`() = runBlocking {
        var addressedRow: String? = null
        var cancelled = 0
        DialogSpiBridge.voices = { JSONObject().put("open", true).put("taskId", "r-2") }
        DialogSpiBridge.openVoices = { taskId -> addressedRow = taskId; true }
        DialogSpiBridge.cancelVoices = { cancelled += 1; true }
        dialog("voices", entry = "open:r-2")
        assertEquals("r-2", addressedRow)
        dialog("voices", entry = "cancel")
        assertEquals(1, cancelled)
    }

    @Test
    fun `an unparseable voices count answers the error`() = runBlocking {
        DialogSpiBridge.voices = { JSONObject().put("open", true) }
        val json = dialog("voices", entry = "pick:many")
        assertTrue(json.has("error"))
    }

    @Test
    fun `the op is listed in help`() = runBlocking {
        val json = JSONObject(ops.handle(TestSpiOps.OP_HELP))
        val listed = json.getJSONArray("ops").let { array ->
            (0 until array.length()).any { array.getString(it) == TestSpiOps.OP_DIALOG }
        }
        assertTrue("dialog must be listed in the help ops array", listed)
    }
}
