package com.antivocale.app.data

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.antivocale.app.testing.RepoFiles
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * TASK-1316 slice 2: the same-named file lookup in the granted voice-notes
 * tree, AC#8's arm. The walk is a folder LISTING only (display name and
 * last-modified projection, never a document body), the numeric counter
 * folders are walked NEWEST FIRST (deterministic when two counters could
 * hold the same PTT name), unreadable folders are skipped, and the whole
 * walk is bounded. The fake tree rides Robolectric's shadow resolver: one
 * cursor per children URI the production code builds, so the DocumentsContract
 * addressing itself is under test (the BaseCursor delegation is the
 * SizeCursor precedent in SharedAudioHandlerDurationProbeTest).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class VoiceNoteSameNameClockTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val treeUri: Uri = Uri.parse(
        "content://com.android.externalstorage.documents/tree/primary:Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes")
    private val name = "PTT-20261209-WA0001.opus"

    /** Robolectric's cursor registration wants a BaseCursor (deprecated in
     *  4.12 with no replacement); delegate the Cursor semantics to a real
     *  MatrixCursor, whose close is harmless unlike BaseCursor's throwing
     *  default. */
    @Suppress("DEPRECATION")
    private open class ListingCursor(
        columns: Array<String>,
        rows: List<List<Any?>> = emptyList(),
    ) : org.robolectric.fakes.BaseCursor() {
        private val cursor = MatrixCursor(columns).apply { rows.forEach { addRow(it) } }
        override fun getCount(): Int = cursor.count
        override fun moveToFirst(): Boolean = cursor.moveToFirst()
        override fun moveToNext(): Boolean = cursor.moveToNext()
        override fun getColumnCount(): Int = cursor.columnCount
        override fun getColumnName(column: Int): String = cursor.getColumnName(column)
        override fun isNull(column: Int): Boolean = cursor.isNull(column)
        override fun getType(column: Int): Int = cursor.getType(column)
        override fun getLong(column: Int): Long = cursor.getLong(column)
        override fun getString(column: Int): String? = cursor.getString(column)
        override fun close() = cursor.close()
    }

    private val nameColumns = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
    private val listingColumns = arrayOf(
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED)

    private fun names(vararg folders: String) =
        ListingCursor(nameColumns, folders.map { listOf<Any?>(it) })

    private fun listing(vararg rows: Pair<String, Long?>) =
        ListingCursor(listingColumns, rows.map { listOf<Any?>(it.first, it.second) })

    /** Records which folders were actually read (the newest-first pin). */
    @Suppress("DEPRECATION")
    private inner class RecordingListing(
        private val folder: String,
        rows: List<List<Any?>>,
    ) : ListingCursor(listingColumns, rows) {
        private var recorded = false
        override fun moveToNext(): Boolean {
            if (!recorded) {
                recorded = true
                queried.add(folder)
            }
            return super.moveToNext()
        }
    }

    private val queried = mutableListOf<String>()

    @Suppress("DEPRECATION")
    private fun register(uri: Uri, cursor: org.robolectric.fakes.BaseCursor) {
        Shadows.shadowOf(context.contentResolver).setCursor(uri, cursor)
    }

    private fun childrenUriOf(counter: String?): Uri =
        DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            if (counter == null) DocumentsContract.getTreeDocumentId(treeUri)
            else "${DocumentsContract.getTreeDocumentId(treeUri)}/$counter")

    @Test
    fun `a same-named file in a counter folder answers its last-modified`() = runBlocking {
        register(childrenUriOf(null), names("7", "3"))
        register(childrenUriOf("7"), listing(name to 1_765_272_345_000L, "other.opus" to 1L))

        assertEquals(
            1_765_272_345_000L,
            VoiceNoteSameNameClock.lastModifiedOrNull(context, treeUri.toString(), name))
    }

    @Test
    fun `counter folders are walked newest first`() = runBlocking {
        register(childrenUriOf(null), names("3", "11", "7"))
        register(childrenUriOf("11"), RecordingListing("11", emptyList()))
        register(childrenUriOf("7"), RecordingListing("7", emptyList()))
        // The match lives in the OLDEST walked folder: reaching it after
        // 11 and 7 proves the numeric descending order.
        register(childrenUriOf("3"), RecordingListing("3", listOf(listOf<Any?>(name, 42L))))

        assertEquals(42L, VoiceNoteSameNameClock.lastModifiedOrNull(context, treeUri.toString(), name))
        assertEquals(listOf("11", "7", "3"), queried)
    }

    @Test
    fun `an exact-name miss answers null`() = runBlocking {
        register(childrenUriOf(null), names("7"))
        register(childrenUriOf("7"),
            listing("PTT-20261210-WA0001.opus" to 1L, "PTT-20261209-WA0002.opus" to 2L))

        assertNull(VoiceNoteSameNameClock.lastModifiedOrNull(context, treeUri.toString(), name))
    }

    @Test
    fun `no tree answers null`() = runBlocking {
        assertNull(VoiceNoteSameNameClock.lastModifiedOrNull(context, null, name))
    }

    @Test
    fun `an unreadable counter folder is skipped, not fatal`() = runBlocking {
        register(childrenUriOf(null), names("9", "7"))
        @Suppress("DEPRECATION")
        val throwing = object : ListingCursor(listingColumns) {
            override fun moveToNext(): Boolean = throw UnsupportedOperationException("folder gone")
        }
        register(childrenUriOf("9"), throwing)
        register(childrenUriOf("7"), listing(name to 7L))

        assertEquals(7L, VoiceNoteSameNameClock.lastModifiedOrNull(context, treeUri.toString(), name))
    }

    @Test
    fun `the walk is bounded and a match beyond the cap is not found`() = runBlocking {
        // The cap walks the 512 NEWEST folders; the match sits in folder 1,
        // the oldest, beyond it.
        register(childrenUriOf(null), names(*(1..600).map { it.toString() }.toTypedArray()))
        register(childrenUriOf("1"), listing(name to 1L))

        assertNull(VoiceNoteSameNameClock.lastModifiedOrNull(context, treeUri.toString(), name))
    }

    @Test
    fun `the listing projection carries names and times only, never content`() {
        // Privacy contract, AC#8: the lookup reads the folder listing only.
        // Pinned on the source (the one place the projection is spelled).
        val source = RepoFiles.readText("src/main/java/com/antivocale/app/data/VoiceNoteSameNameClock.kt")
        assertTrue(
            "the children query's projection must be exactly display name + last modified",
            Regex("arrayOf\\(\\s*DocumentsContract\\.Document\\.COLUMN_DISPLAY_NAME,\\s*DocumentsContract\\.Document\\.COLUMN_LAST_MODIFIED\\s*\\)")
                .containsMatchIn(source))
        assertTrue("the walk must never open a document", !source.contains("openInputStream"))
        assertTrue(
            "the walk must never read a size or a document body column",
            !source.contains("COLUMN_SIZE") && !source.contains("COLUMN_DOCUMENT_ID"))
    }
}
