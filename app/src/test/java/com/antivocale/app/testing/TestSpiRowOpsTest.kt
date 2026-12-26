package com.antivocale.app.testing

import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.antivocale.app.data.ExternalModelImportOperations
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.data.local.AppDatabase
import com.antivocale.app.data.local.LogDao
import com.antivocale.app.data.local.LogEntity
import com.antivocale.app.transcription.TimedSegment
import com.antivocale.app.data.local.TimedSegmentsConverter
import com.antivocale.app.data.local.TranscriptTextStore
import com.antivocale.app.service.ResultNotificationFactory
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * TASK-912: the row-backed ops against the REAL paths (Room + the parts
 * seam), the same construction the backup-ops suite uses. notify_row posts
 * through the production factory: the row's transcript derives through the
 * TASK-598 pair over the TASK-1122 seam, the notification lands under a
 * reserved-band id, and the posted notification carries the
 * speaker-annotated body the History preview would render (Robolectric's
 * NotificationManager shadow is the read side; the device trial covers the
 * visual). playback_toggle's row-level error arms ride the same Room; its
 * positive path is the device trial (the controller's own state machine
 * has its seam test in ResultPlaybackControllerTest).
 */
@RunWith(AndroidJUnit4::class)
class TestSpiRowOpsTest {

    private lateinit var db: AppDatabase
    private lateinit var logDao: LogDao
    private lateinit var store: TranscriptTextStore
    private lateinit var fake: FakePreferencesManager
    private lateinit var ops: TestSpiOps
    private lateinit var context: Context

    private val stubImporter = object : ExternalModelImportOperations {
        override suspend fun importFromDirectory(src: File, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, displayName: String?, linkedCatalog: com.antivocale.app.data.LinkedCatalogRef?, licence: String?): ExternalModelRecord = throw UnsupportedOperationException()
        override suspend fun importFromTreeUri(context: android.content.Context, treeUri: android.net.Uri, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean): ExternalModelRecord = throw UnsupportedOperationException()
        override suspend fun importFromUrl(url: String, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, onProgress: com.antivocale.app.data.ExternalImportProgress): ExternalModelRecord = throw UnsupportedOperationException()
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        // postIfPermitted's explicit grant check: Robolectric leaves runtime
        // permissions denied by default, so the op's posting path needs the
        // same grant a debug device has already given the app.
        shadowOf(context as android.app.Application)
            .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        logDao = db.logDao()
        store = TranscriptTextStore(db, logDao, db.transcriptPartDao())
        fake = FakePreferencesManager()
        ops = TestSpiOps(
            fake, ExternalModelStore(fake), stubImporter,
            appContext = context, logDao = logDao, transcriptTextStore = store)
    }

    @After
    fun tearDown() {
        try { db.close() } catch (_: Exception) {}
    }

    /** A diarized row: cues carrying speaker ids the 598 pair annotates. */
    private fun seedRow(id: String, text: String, cues: List<TimedSegment>) = runBlocking {
        logDao.insert(LogEntity(
            id = id, timestamp = System.currentTimeMillis(), taskId = "task-$id",
            type = "AUDIO", status = "SUCCESS",
            result = text, segments = TimedSegmentsConverter.toJson(cues),
            detectedLanguage = "it", isPartial = true, failedChunkCount = 2))
    }

    @Test
    fun `notify_row posts the row's notification under a reserved-band id`() = runBlocking {
        val cues = listOf(
            TimedSegment(startMs = 0, endMs = 900, text = "prima battuta", speaker = 0),
            TimedSegment(startMs = 1000, endMs = 1900, text = "seconda battuta", speaker = 1),
        )
        // The stored text IS the cues' plain join: the annotation renders the
        // raw cue texts with their turn prefixes.
        seedRow("n1", "prima battuta seconda battuta", cues)

        val json = JSONObject(ops.handle(TestSpiOps.OP_NOTIFY_ROW, value = "n1"))

        assertEquals("notify_row", json.getString("op"))
        assertEquals("task-n1", json.getString("taskId"))
        val postedId = json.getInt("id")
        assertTrue(
            "the re-post rides the reserved result band (id=$postedId)",
            postedId >= ResultNotificationFactory.RESULT_NOTIFICATION_ID_BASE)

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val posted = shadowOf(manager).getNotification(postedId)
        assertNotNull("the notification is live under the replied id", posted)
        // The 598 contract: the body is the SPEAKER-ANNOTATED rendering the
        // History preview shows, not the raw stored text.
        val body = posted!!.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString()
            ?: posted.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
        assertEquals("SPEAKER 1: prima battuta\nSPEAKER 2: seconda battuta", body)
        // The row's partial status rode along: the title is the partial
        // plural with the failed-chunk count, not the complete title.
        val title = posted.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString()
        assertEquals("Transcription incomplete (2 chunks failed)", title)
    }

    @Test
    fun `notify_row falls back to the stored text on an unlabeled row`() = runBlocking {
        // No speaker labels: the 598 pair keeps the stored text unchanged.
        seedRow("n2", "testo semplice senza diarizzazione", emptyList())

        val json = JSONObject(ops.handle(TestSpiOps.OP_NOTIFY_ROW, value = "n2"))
        val postedId = json.getInt("id")
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val posted = shadowOf(manager).getNotification(postedId)
        assertNotNull(posted)
        val body = posted!!.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString()
            ?: posted.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
        assertEquals("testo semplice senza diarizzazione", body)
    }

    @Test
    fun `notify_row answers the unknown-row error without posting`() = runBlocking {
        val json = JSONObject(ops.handle(TestSpiOps.OP_NOTIFY_ROW, value = "no-such-row"))
        assertTrue(json.getString("error").contains("no row with id 'no-such-row'"))
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertEquals(0, shadowOf(manager).getAllNotifications().size)
    }

    @Test
    fun `notify_row answers the not-completed error for a non-SUCCESS row without posting`() = runBlocking {
        // TASK-1159: a result notification for a run that never completed
        // would lie about the run; every non-SUCCESS status is refused.
        logDao.insert(LogEntity(
            id = "np1", timestamp = System.currentTimeMillis(), taskId = "task-np1",
            type = "AUDIO", status = "PAUSED", result = "testo di una corsa sospesa"))

        val json = JSONObject(ops.handle(TestSpiOps.OP_NOTIFY_ROW, value = "np1"))

        assertEquals("notify_row", json.getString("op"))
        assertTrue(
            "expected the not-completed error naming the status, got: $json",
            json.getString("error").contains("PAUSED"))
        assertTrue(json.getString("error").contains("not a completed run"))
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertEquals(0, shadowOf(manager).getAllNotifications().size)
    }

    @Test
    fun `the nav history probe clears a real task id and names an unknown one`() = runBlocking {
        // TASK-1159: the receiver's op=nav history:<task id> arm rides this
        // probe BEFORE the activity start; seedRow mints task ids as
        // task-<row id>.
        seedRow("h1", "testo della riga navigata", emptyList())

        assertNull("a real task id may proceed", ops.navHistoryError("task-h1"))
        val unknown = ops.navHistoryError("task-nope")
        assertTrue(
            "expected the no-row error naming the task id, got: $unknown",
            unknown!!.contains("no row with task id 'task-nope'"))
    }

    @Test
    fun `the nav history probe mirrors the History list window`() = runBlocking {
        // TASK-1159 review: getAll renders only the 500 most recent rows and
        // the highlight effect reads that capped list, so a row beyond the
        // window cannot be scrolled to or expanded; the probe must refuse
        // it exactly like a typo'd id instead of letting a silent no-op
        // through the validation.
        repeat(501) { i ->
            logDao.insert(LogEntity(
                id = "w$i", timestamp = 1_000_000L + i, taskId = "task-w$i",
                type = "AUDIO", status = "SUCCESS", result = "testo $i"))
        }

        assertNull("the newest row is inside the window", ops.navHistoryError("task-w500"))
        val oldest = ops.navHistoryError("task-w0")
        assertTrue(
            "expected the beyond-window error, got: $oldest",
            oldest!!.contains("no row with task id 'task-w0' in History's recent window"))
        // The hint must not send scripts back with a row id (the sheet_open
        // trap): it names log_read as the task-id source.
        assertTrue(oldest.contains("ROW ids"))
    }

    @Test
    fun `playback_toggle answers the no-playable-audio error for a row without a file`() = runBlocking {
        logDao.insert(LogEntity(
            id = "p1", timestamp = System.currentTimeMillis(), taskId = "task-p1",
            type = "AUDIO", status = "SUCCESS", result = "testo"))

        val json = JSONObject(ops.handle(TestSpiOps.OP_PLAYBACK_TOGGLE, value = "p1"))

        assertEquals("playback_toggle", json.getString("op"))
        assertTrue(
            "expected the audio-gone error, got: $json",
            json.getString("error").contains("no playable audio"))
    }

    @Test
    fun `playback_toggle answers the unknown-row error`() = runBlocking {
        val json = JSONObject(ops.handle(TestSpiOps.OP_PLAYBACK_TOGGLE, value = "no-such-row"))
        assertTrue(json.getString("error").contains("no row with id 'no-such-row'"))
    }

    @Test
    fun `log plants a playable row through the entry extra and playback names a gone file`() = runBlocking {
        // TASK-912: entry = the row's absolute audio file path; a file the
        // uid cannot see stays the LOUD error arm, but the planted row now
        // carries the path (log_read renders it).
        val json = JSONObject(ops.handle(TestSpiOps.OP_LOG,
            value = "testo della riga riproducibile",
            entry = "/data/user/0/com.antivocale.app.debug/files/shared_audio/gone.wav"))
        val plantedId = json.getString("id")

        val row = JSONObject(ops.handle(TestSpiOps.OP_LOG_READ, value = plantedId))
        assertEquals("/data/user/0/com.antivocale.app.debug/files/shared_audio/gone.wav",
            row.getString("filePath"))

        val toggle = JSONObject(ops.handle(TestSpiOps.OP_PLAYBACK_TOGGLE, value = plantedId))
        assertTrue(
            "expected the audio-gone error naming the path, got: $toggle",
            toggle.getString("error").contains("gone.wav"))
    }
}
