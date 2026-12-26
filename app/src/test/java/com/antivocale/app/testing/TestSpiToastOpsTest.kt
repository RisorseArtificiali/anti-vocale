package com.antivocale.app.testing

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.antivocale.app.R
import com.antivocale.app.data.ExternalModelImportOperations
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.util.ToastCompat
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TASK-1159 slice E: the toast readback op against the REAL recording path.
 * Robolectric drives ToastCompat.show itself, the same production entry the
 * migrated re-run feedback sites ride (LogsViewModel's gone-file guard and
 * identify-speakers tap, NotificationActionReceiver's rerun arms), so the
 * pin proves the whole chain: show -> the debug-gated recording ->
 * op=toast_read. The nothing-recorded arm must answer the ERROR envelope,
 * the loud-arm convention of this task's slices (a feedback verification
 * that fired no toast reads as a failure, not a soft null).
 */
@RunWith(AndroidJUnit4::class)
class TestSpiToastOpsTest {

    private lateinit var fake: FakePreferencesManager
    private lateinit var ops: TestSpiOps
    private lateinit var context: Context

    private val stubImporter = object : ExternalModelImportOperations {
        override suspend fun importFromDirectory(src: File, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, displayName: String?, linkedCatalog: com.antivocale.app.data.LinkedCatalogRef?, licence: String?): ExternalModelRecord = throw UnsupportedOperationException()
        override suspend fun importFromTreeUri(context: Context, treeUri: android.net.Uri, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean): ExternalModelRecord = throw UnsupportedOperationException()
        override suspend fun importFromUrl(url: String, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, onProgress: com.antivocale.app.data.ExternalImportProgress): ExternalModelRecord = throw UnsupportedOperationException()
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        fake = FakePreferencesManager()
        ops = TestSpiOps(fake, ExternalModelStore(fake), stubImporter)
        // The recording is process-global state: every test starts from the
        // nothing-recorded arm it must be able to prove in isolation.
        ToastCompat.clearLastShownMessageForTest()
    }

    @After
    fun tearDown() {
        ToastCompat.clearLastShownMessageForTest()
    }

    @Test
    fun `toast_read answers the last message shown`() = runBlocking {
        ToastCompat.show(context, "feedback di prova")
        val json = JSONObject(ops.handle(TestSpiOps.OP_TOAST_READ))
        assertEquals("feedback di prova", json.getString("message"))
        assertFalse(json.getBoolean("messageTruncated"))
    }

    @Test
    fun `toast_read answers the resolved string for a resId toast`() = runBlocking {
        ToastCompat.show(context, R.string.copied_to_clipboard)
        val json = JSONObject(ops.handle(TestSpiOps.OP_TOAST_READ))
        // The resId arm records the text the user saw, not the resource
        // number: the readback answers the localized string itself.
        assertEquals(
            context.getString(R.string.copied_to_clipboard),
            json.getString("message"))
    }

    @Test
    fun `toast_read caps a long message and flags the truncation`() = runBlocking {
        ToastCompat.show(context, "x".repeat(TestSpiOps.TOAST_READ_CAP + 50))
        val json = JSONObject(ops.handle(TestSpiOps.OP_TOAST_READ))
        assertEquals(TestSpiOps.TOAST_READ_CAP, json.getString("message").length)
        assertTrue(json.getBoolean("messageTruncated"))
    }

    @Test
    fun `toast_read answers the error envelope when nothing is recorded`() = runBlocking {
        val json = JSONObject(ops.handle(TestSpiOps.OP_TOAST_READ))
        assertTrue(
            "the nothing-recorded arm must answer the error envelope, not ok-with-null",
            json.has("error"))
        assertTrue(json.getString("error").contains("no toast recorded"))
    }

    @Test
    fun `a later toast replaces the earlier one`() = runBlocking {
        ToastCompat.show(context, "prima")
        ToastCompat.show(context, "seconda")
        val json = JSONObject(ops.handle(TestSpiOps.OP_TOAST_READ))
        assertEquals("seconda", json.getString("message"))
    }
}
