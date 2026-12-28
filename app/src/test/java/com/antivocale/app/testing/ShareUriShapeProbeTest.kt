package com.antivocale.app.testing

import android.content.Context
import android.database.MatrixCursor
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
import org.robolectric.Shadows

/**
 * TASK-1316 slice 1: the share-URI shape probe's JVM battery. The three
 * AC shapes ride fake cursors (a real MatrixCursor delegate per shape,
 * registered on the resolver URI): a provider offering no date column,
 * one offering a date column with a value, and a provider whose only
 * date lives in the display name. The privacy contract is pinned in the
 * same tests that read the shape: the display name, any non-date
 * column's value and any exception's message must never land in the
 * record, and the two source-scan tests pin the structural claims the
 * JVM cannot flip per variant (record's debug gate before any resolver
 * access, and the probe riding the share funnel's origin IO block), the
 * conformance-suite style.
 */
@RunWith(AndroidJUnit4::class)
class ShareUriShapeProbeTest {

    private lateinit var context: Context
    private lateinit var ops: TestSpiOps
    private val uri: Uri = Uri.parse("content://com.example.shareprovider/clips/7")

    /** Robolectric's cursor registration wants a BaseCursor (deprecated in
     *  4.12 with no replacement); delegate the Cursor semantics to a real
     *  MatrixCursor, whose native type mapping is the exact FIELD_TYPE
     *  vocabulary the probe reads, and whose close is harmless unlike
     *  BaseCursor's throwing default (the SizeCursor precedent in
     *  SharedAudioHandlerDurationProbeTest). No rows added answers the
     *  no-row arm. */
    @Suppress("DEPRECATION")
    private class ShareShapeCursor(columns: Array<String>, row: List<Any?> = emptyList()) :
        org.robolectric.fakes.BaseCursor() {
        private val cursor = MatrixCursor(columns).apply { if (row.isNotEmpty()) addRow(row) }
        override fun getCount(): Int = cursor.count
        override fun moveToFirst(): Boolean = cursor.moveToFirst()
        override fun getColumnCount(): Int = cursor.columnCount
        override fun getColumnName(column: Int): String = cursor.getColumnName(column)
        override fun isNull(column: Int): Boolean = cursor.isNull(column)
        override fun getType(column: Int): Int = cursor.getType(column)
        override fun getLong(column: Int): Long = cursor.getLong(column)
        override fun getDouble(column: Int): Double = cursor.getDouble(column)
        override fun getString(column: Int): String? = cursor.getString(column)
        override fun close() = cursor.close()
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ops = TestSpiOps(FakePreferencesManager(), ExternalModelStore(FakePreferencesManager()), FailLoudExternalImporter)
        // The record slot is process-global: every test starts from the
        // nothing-recorded arm it must be able to prove in isolation.
        ShareUriShapeProbe.clearForTest()
    }

    @After
    fun tearDown() {
        ShareUriShapeProbe.clearForTest()
    }

    @Suppress("DEPRECATION")
    private fun recordThrough(cursor: org.robolectric.fakes.BaseCursor, mimeType: String? = "audio/ogg"): String {
        Shadows.shadowOf(context.contentResolver).setCursor(uri, cursor)
        ShareUriShapeProbe.record(context, uri, mimeType)
        return ShareUriShapeProbe.lastRecorded()
            ?: error("record() wrote no record")
    }

    private fun columns(record: String): JSONArray = JSONObject(record).getJSONArray("columns")

    // ------------------------------------------------------------------
    // AC shape 1: no date column (the FileProvider baseline).
    // ------------------------------------------------------------------

    @Test
    fun `a provider with no date column records names, null-ness and type only`() {
        val name = "PTT-20251228-wa0042.opus"
        val record = recordThrough(
            ShareShapeCursor(arrayOf("_display_name", "_size"), listOf(name, 987654321L)))
        val root = JSONObject(record)
        assertEquals("content", root.getString("scheme"))
        assertEquals("com.example.shareprovider", root.getString("authority"))
        assertEquals("audio/ogg", root.getString("mime"))
        assertEquals("ok", root.getString("query"))
        assertEquals(1, root.getInt("rows"))

        val display = columns(record).getJSONObject(0)
        assertEquals("_display_name", display.getString("name"))
        assertFalse(display.getBoolean("null"))
        assertEquals("STRING", display.getString("type"))
        assertEquals(name.length, display.getInt("nameLen"))
        assertEquals("opus", display.getString("nameExt"))
        assertEquals("2025-12-28", display.getString("nameDate"))

        val size = columns(record).getJSONObject(1)
        assertEquals("_size", size.getString("name"))
        assertFalse(size.getBoolean("null"))
        assertEquals("INTEGER", size.getString("type"))

        // The privacy contract: the size's VALUE (not a date column), the
        // name itself and any fragment of it never land in the record.
        assertFalse("the non-date column's value must never be recorded", record.contains("987654321"))
        assertFalse("the display name must never be recorded", record.contains(name))
        assertFalse("no name fragment may leak", record.contains("wa0042"))
        assertFalse(record.contains("PTT-2025"))
    }

    // ------------------------------------------------------------------
    // AC shape 2: a date column with a value.
    // ------------------------------------------------------------------

    @Test
    fun `a date column records its numeric value and the display column records none`() {
        val record = recordThrough(
            ShareShapeCursor(
                arrayOf("_display_name", "date_modified", "datetaken"),
                listOf("voicenote.opus", 1735400000L, 1735400.5)))
        val date = columns(record).getJSONObject(1)
        assertEquals("date_modified", date.getString("name"))
        assertEquals("INTEGER", date.getString("type"))
        assertEquals(1735400000L, date.getLong("value"))
        // A FLOAT-typed date column is still a numeric date and rides too.
        val floatDate = columns(record).getJSONObject(2)
        assertEquals("datetaken", floatDate.getString("name"))
        assertEquals("FLOAT", floatDate.getString("type"))
        assertEquals(1735400.5, floatDate.getDouble("value"), 0.0)
        val display = columns(record).getJSONObject(0)
        assertFalse("a non-date column never carries a value", display.has("value"))
        assertEquals("voicenote.opus".length, display.getInt("nameLen"))
    }

    @Test
    fun `the date-column families the AC names are all classified as dates`() {
        for (name in listOf("last_modified", "date_modified", "date_taken", "date_added", "datetaken", "last_updated")) {
            assertTrue("'$name' must classify as a date column", ShareUriShapeProbe.isDateColumn(name))
        }
        for (name in listOf("_display_name", "_size", "duration", "mime_type", "update_count", "taken_count", "modified_rows")) {
            assertFalse("'$name' must not classify as a date column", ShareUriShapeProbe.isDateColumn(name))
        }
    }

    // ------------------------------------------------------------------
    // AC shape 3: a date only in the display name.
    // ------------------------------------------------------------------

    @Test
    fun `a date only in the display name records the parsed date and never the name`() {
        val record = recordThrough(
            ShareShapeCursor(arrayOf("_display_name"), listOf("SECRET-PTT-20261228-wa0001.opus")))
        val display = columns(record).getJSONObject(0)
        assertEquals("2026-12-28", display.getString("nameDate"))
        assertEquals("opus", display.getString("nameExt"))
        // The name itself is discarded once its shape facts are derived.
        assertFalse(record.contains("SECRET"))
        assertFalse(record.contains("wa0001"))
    }

    @Test
    fun `an eight digit run that is not a real date is not a date`() {
        val record = recordThrough(
            ShareShapeCursor(arrayOf("_display_name"), listOf("AUD-99999999.opus")))
        assertTrue(columns(record).getJSONObject(0).isNull("nameDate"))
    }

    @Test
    fun `a name without a dot answers no extension and no date`() {
        val record = recordThrough(
            ShareShapeCursor(arrayOf("_display_name"), listOf("voicenote")))
        val display = columns(record).getJSONObject(0)
        assertTrue(display.isNull("nameExt"))
        assertTrue(display.isNull("nameDate"))
    }

    @Test
    fun `a dotted name word is content and never lands as the extension`() {
        val record = recordThrough(
            ShareShapeCursor(arrayOf("_display_name"), listOf("bozza.marco")))
        val display = columns(record).getJSONObject(0)
        assertTrue("a name word after a dot is not an extension", display.isNull("nameExt"))
        // The privacy pin: the tail word never reaches the record.
        assertFalse(record.contains("marco"))
    }

    // ------------------------------------------------------------------
    // Defensive arms.
    // ------------------------------------------------------------------

    @Test
    fun `a cursor with no rows records the column names only`() {
        val record = recordThrough(ShareShapeCursor(arrayOf("_display_name", "_size")))
        val root = JSONObject(record)
        assertEquals(0, root.getInt("rows"))
        val display = columns(record).getJSONObject(0)
        assertEquals("_display_name", display.getString("name"))
        assertFalse("type and null are row reads and must be absent with no row", display.has("type"))
        assertFalse(display.has("null"))
    }

    @Test
    fun `a null cursor answers the null-query arm`() {
        val record = ShareUriShapeProbe.buildRecord(uri, "audio/ogg", null)
        assertEquals("null", JSONObject(record).getString("query"))
    }

    @Test
    fun `the error arm records the failure class and never the message`() {
        val record = ShareUriShapeProbe.errorRecord(
            uri, "audio/ogg",
            SecurityException("content://com.example.shareprovider/private/path"))
        val root = JSONObject(record)
        assertEquals("error:SecurityException", root.getString("query"))
        assertEquals("content", root.getString("scheme"))
        assertFalse("the exception message can echo the URI and must never land", record.contains("/private/path"))
    }

    @Test
    fun `a pathological column count is capped`() {
        val many = (0 until ShareUriShapeProbe.COLUMN_CAP + 6).map { "c$it" }
        val record = recordThrough(
            ShareShapeCursor(many.toTypedArray(), many.indices.map { it.toLong() }))
        val root = JSONObject(record)
        assertEquals(ShareUriShapeProbe.COLUMN_CAP, root.getJSONArray("columns").length())
        assertTrue(root.getBoolean("columnsTruncated"))
    }

    @Test
    fun `a pathological column name is cut and flagged`() {
        val longName = "c" + "x".repeat(ShareUriShapeProbe.COLUMN_NAME_CAP + 40)
        val record = recordThrough(ShareShapeCursor(arrayOf(longName), listOf(1L)))
        val column = columns(record).getJSONObject(0)
        assertEquals(ShareUriShapeProbe.COLUMN_NAME_CAP, column.getString("name").length)
        assertTrue(column.getBoolean("nameTruncated"))
    }

    @Test
    fun `a throwing provider lands in the record's own error arm`() {
        @Suppress("DEPRECATION")
        val bomb = object : org.robolectric.fakes.BaseCursor() {
            override fun getCount(): Int = throw UnsupportedOperationException("boom content://private")
        }
        val record = recordThrough(bomb)
        val root = JSONObject(record)
        assertEquals("error:UnsupportedOperationException", root.getString("query"))
        // The real-path privacy pin: the exception MESSAGE never lands.
        assertFalse(record.contains("boom"))
        assertFalse(record.contains("private"))
    }

    // ------------------------------------------------------------------
    // The op chain (record through the resolver, read through the SPI).
    // ------------------------------------------------------------------

    @Test
    fun `share_uri_shape answers the recorded shape`() = runBlocking {
        recordThrough(
            ShareShapeCursor(
                arrayOf("_display_name", "date_modified"), listOf("voicenote.opus", 1735400000L)))
        val json = JSONObject(ops.handle(TestSpiOps.OP_SHARE_URI_SHAPE))
        assertEquals("share_uri_shape", json.getString("op"))
        val record = json.getJSONObject("record")
        assertEquals("com.example.shareprovider", record.getString("authority"))
        assertEquals(1735400000L, record.getJSONArray("columns").getJSONObject(1).getLong("value"))
    }

    @Test
    fun `share_uri_shape answers the error envelope when nothing is recorded`() = runBlocking {
        val json = JSONObject(ops.handle(TestSpiOps.OP_SHARE_URI_SHAPE))
        assertTrue(
            "the nothing-recorded arm must answer the error envelope, not ok-with-null",
            json.has("error"))
        assertTrue(json.getString("error").contains("no share recorded"))
    }

    @Test
    fun `a later share replaces the earlier record`() = runBlocking {
        recordThrough(ShareShapeCursor(arrayOf("_display_name"), listOf("PTT-20251228-wa0042.opus")))
        recordThrough(ShareShapeCursor(arrayOf("_display_name"), listOf("PTT-20261228-wa0001.opus")))
        val json = JSONObject(ops.handle(TestSpiOps.OP_SHARE_URI_SHAPE))
        assertEquals(
            "2026-12-28",
            json.getJSONObject("record").getJSONArray("columns").getJSONObject(0).getString("nameDate"))
    }

    // ------------------------------------------------------------------
    // Structural pins (the conformance-suite style: the JVM suite cannot
    // flip BuildConfig.DEBUG per variant, so the two release claims are
    // pinned on the source they are made in).
    // ------------------------------------------------------------------

    @Test
    fun `record gates on BuildConfig DEBUG before any resolver access`() {
        val source = RepoFiles.readText("src/main/java/com/antivocale/app/testing/ShareUriShapeProbe.kt")
        val body = source.substringAfter("fun record(", "").substringBefore("\n\n", "")
        assertTrue("record() not found in the probe source", body.isNotEmpty())
        val gate = body.indexOf("BuildConfig.DEBUG")
        val query = body.indexOf("contentResolver.query")
        assertTrue("the debug gate is missing from record()", gate >= 0)
        assertTrue("the resolver query is missing from record()", query >= 0)
        assertTrue(
            "the debug gate must precede the resolver query: release never queries the provider",
            gate < query)
    }

    @Test
    fun `the probe call precedes the staged copy of the share funnel`() {
        // TASK-1316 AC#10: the probe moved BEFORE copyToAppStorage so a
        // share whose copy fails still records the shape (the emulator
        // leg's side finding). The production origin read stays in its own
        // post-copy IO block; the probe keeps its own IO lane too (no
        // main-thread provider IO either side of the copy).
        val source = RepoFiles.readText("src/main/java/com/antivocale/app/receiver/ShareReceiverActivity.kt")
        val body = source.substringAfter("private fun processSharedAudio(", "")
            .substringBefore("\n    /**", "")
        assertTrue("processSharedAudio not found in the receiver source", body.isNotEmpty())
        val probe = body.indexOf("ShareUriShapeProbe.record")
        val copy = body.indexOf("SharedAudioHandler.copyToAppStorage")
        val origin = body.indexOf("SourceTimestamps.lastModifiedOrNull")
        assertTrue("the probe call is missing from the share funnel", probe >= 0)
        assertTrue("the staged copy is missing from the funnel", copy >= 0)
        assertTrue("the production origin read is missing from the funnel", origin >= 0)
        assertTrue(
            "the probe must run BEFORE the staged copy (a failed copy still records the shape)",
            probe < copy)
        assertTrue(
            "the probe needs its own IO lane (no main-thread provider IO before the copy)",
            body.lastIndexOf("withContext(Dispatchers.IO)", probe) >= 0)
    }
}
