package com.antivocale.app.testing

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.OpenableColumns
import com.antivocale.app.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/**
 * TASK-1316 slice 1: the share-URI shape probe, the debug-build instrument
 * behind the `share_uri_shape` TEST_SPI op. A WhatsApp share never carries
 * an origin timestamp (the coordinator's export evidence: null on all 27
 * share rows), and the one production read ([com.antivocale.app.util.SourceTimestamps])
 * asks for DocumentsContract's last-modified column alone; which columns
 * the share URI actually offers was never observed on a device. This probe
 * records the SHAPE of what the provider offers, never the content:
 * scheme, authority, MIME type, the column names of a full-projection
 * query with each column's null-ness and cursor type, the numeric value
 * of date columns alone (INTEGER or FLOAT typed; the fix's candidate
 * source), and of the display name only its length, its extension (a
 * known file type's tail; a dotted name word is content and answers no
 * extension) and whether it embeds a date (the parsed date itself).
 * Never recorded:
 * the display name, the audio, the transcript, the sender, or any
 * non-date column's value; the name is discarded the moment its three
 * shape facts are derived.
 *
 * Process RAM only ([lastRecorded]), never persisted, one slot: the LAST
 * shared item wins, batch included. Written in debug builds only (the
 * [BuildConfig.DEBUG] gate in [record], ToastCompat's recording
 * convention), so release never writes; the readback lives behind the
 * debug-only SPI receiver, so release never reads either, and the release
 * share flow executes its block unchanged. No [Exception] ever reaches
 * the share flow: every provider failure lands as the record's own
 * error arm (the exception's class name, never its message, which can
 * echo the URI's path). An [Error] (the OOM class) does propagate, into
 * the share flow's own Throwable catch, which owns the per-file exit
 * accounting.
 */
object ShareUriShapeProbe {

    /** Defensive binder bound for the reply the op renders this record into;
     *  a real share provider returns a handful of columns. */
    internal const val COLUMN_CAP = 64

    /** The same binder bound for the one unbounded provider-controlled
     *  string the record carries, a column NAME: longer names are cut and
     *  flagged (nameTruncated) so a pathological provider cannot blow the
     *  broadcast reply (TOAST_READ_CAP's discipline). */
    internal const val COLUMN_NAME_CAP = 64

    @Volatile
    private var lastRecord: String? = null

    /** The `share_uri_shape` op's read side. */
    internal fun lastRecorded(): String? = lastRecord

    /** JVM-suite isolation for the process-global slot: every test starts
     *  from the nothing-recorded arm it must be able to prove. */
    internal fun clearForTest() {
        lastRecord = null
    }

    /**
     * Called from the share flow's IO lane (ShareReceiverActivity, beside
     * the SourceTimestamps read, while the URI grant is held). No-op
     * unless [BuildConfig.DEBUG]; no [Exception] reaches the share flow
     * (an [Error] propagates to the flow's own catch that accounts the
     * exit).
     */
    fun record(context: Context, uri: Uri, mimeType: String?) {
        if (!BuildConfig.DEBUG) return
        lastRecord = try {
            buildRecord(uri, mimeType,
                context.contentResolver.query(uri, null, null, null, null))
        } catch (e: Exception) {
            errorRecord(uri, mimeType, e)
        }
    }

    /** The provider-refused arm: the query threw (class name only: a
     *  message can echo the URI's path). */
    internal fun errorRecord(uri: Uri, mimeType: String?, failure: Exception): String =
        base(uri, mimeType)
            .put("query", "error:" + failure.javaClass.simpleName)
            .toString()

    /**
     * The record for a (possibly null) cursor: per column the name plus
     * null-ness and cursor type; date columns (the [isDateColumn]
     * families) add their INTEGER or FLOAT value; the display-name column
     * adds nameLen, nameExt and nameDate. With no row the columns carry
     * their names only (type and null are row reads).
     */
    internal fun buildRecord(uri: Uri, mimeType: String?, cursor: Cursor?): String {
        val root = base(uri, mimeType)
        if (cursor == null) return root.put("query", "null").toString()
        cursor.use { c ->
            root.put("query", "ok")
            root.put("rows", c.count)
            val hasRow = c.moveToFirst()
            val shown = minOf(c.columnCount, COLUMN_CAP)
            val columns = JSONArray()
            for (i in 0 until shown) {
                val name = c.getColumnName(i)
                val column = JSONObject().put("name", name.take(COLUMN_NAME_CAP))
                if (name.length > COLUMN_NAME_CAP) column.put("nameTruncated", true)
                if (hasRow) {
                    column.put("null", c.isNull(i))
                    val type = c.getType(i)
                    column.put("type", fieldTypeName(type))
                    if (isDateColumn(name) && !c.isNull(i)) {
                        // The numeric value only, and only for numeric
                        // types: a string-typed date column's value is
                        // text-shaped content and stays unread.
                        when (type) {
                            Cursor.FIELD_TYPE_INTEGER -> column.put("value", c.getLong(i))
                            Cursor.FIELD_TYPE_FLOAT -> column.put("value", c.getDouble(i))
                        }
                    }
                    if (name.equals(OpenableColumns.DISPLAY_NAME, ignoreCase = true) &&
                        !c.isNull(i) && type == Cursor.FIELD_TYPE_STRING
                    ) {
                        // Read once, derive the three shape facts, discard:
                        // the name itself never lands anywhere.
                        val displayName = c.getString(i)
                        column.put("nameLen", displayName.length)
                        column.put("nameExt", extensionOrNull(displayName) ?: JSONObject.NULL)
                        column.put("nameDate", dateInNameOrNull(displayName) ?: JSONObject.NULL)
                    }
                }
                columns.put(column)
            }
            if (c.columnCount > shown) root.put("columnsTruncated", true)
            root.put("columns", columns)
        }
        return root.toString()
    }

    /** The date families the AC names, matched on the SUFFIX of the
     *  lowercased column name: the real families end with their date word
     *  (last_modified, date_modified, date_taken, date_added, datetaken,
     *  last_updated), while a suffixed counter (taken_count,
     *  modified_rows, update_count) ends with its own noun and must not
     *  leak a value as if it were a date. */
    internal fun isDateColumn(name: String): Boolean {
        val n = name.lowercase()
        return n.endsWith("date") || n.endsWith("modified") || n.endsWith("taken") ||
            n.endsWith("added") || n.endsWith("updated")
    }

    /** The parsed ISO date when the name embeds a plausible YYYYMMDD run
     *  (the WhatsApp voice-note naming family), null otherwise: an
     *  8-digit run that is not a real date is not a date. */
    internal fun dateInNameOrNull(displayName: String): String? {
        for (match in Regex("\\d{8}").findAll(displayName)) {
            val digits = match.value
            val year = digits.substring(0, 4).toInt()
            if (year !in 2000..2099) continue
            val date = try {
                LocalDate.of(year, digits.substring(4, 6).toInt(), digits.substring(6, 8).toInt())
            } catch (e: java.time.DateTimeException) {
                continue
            }
            return date.toString()
        }
        return null
    }

    /** The extension tails the record may carry: a PRIVACY bound, not a
     *  taxonomy. Everything after a name's last dot can be a name word
     *  ("bozza.marco"), and only a tail that names a real file type is
     *  safe to record; anything else answers no extension, never the
     *  raw tail. Covers the audio families the app transcribes, the
     *  containers a share intent carries, and the subtitle-import
     *  formats (SharedAudioHandler.isSubtitleFile). */
    private val recordableExtensions = setOf(
        "opus", "oga", "ogg", "m4a", "mp3", "wav", "amr", "aac", "wma", "flac",
        "mp4", "m4v", "mkv", "webm", "mov", "3gp", "srt", "vtt", "txt")

    /** The extension after the last dot when it names a known file type,
     *  null otherwise: a dotted name word is content, not an extension,
     *  and never lands in the record. */
    internal fun extensionOrNull(displayName: String): String? {
        val dot = displayName.lastIndexOf('.')
        if (dot < 0 || dot == displayName.length - 1) return null
        return displayName.substring(dot + 1).lowercase()
            .takeIf { it in recordableExtensions }
    }

    private fun base(uri: Uri, mimeType: String?): JSONObject = JSONObject()
        .put("scheme", uri.scheme ?: JSONObject.NULL)
        .put("authority", uri.authority ?: JSONObject.NULL)
        .put("mime", mimeType ?: JSONObject.NULL)

    private fun fieldTypeName(type: Int): String = when (type) {
        Cursor.FIELD_TYPE_NULL -> "NULL"
        Cursor.FIELD_TYPE_INTEGER -> "INTEGER"
        Cursor.FIELD_TYPE_FLOAT -> "FLOAT"
        Cursor.FIELD_TYPE_STRING -> "STRING"
        Cursor.FIELD_TYPE_BLOB -> "BLOB"
        else -> "type:$type"
    }
}
