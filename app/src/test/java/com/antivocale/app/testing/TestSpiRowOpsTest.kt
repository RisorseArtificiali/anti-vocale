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
import com.antivocale.app.receiver.TaskerRequestReceiver
import com.antivocale.app.service.InferenceService
import com.antivocale.app.service.ResultNotificationFactory
import com.antivocale.app.transcription.BuiltInBackendIds
import java.io.File
import kotlinx.coroutines.runBlocking
import io.mockk.verify
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 *
 * TASK-1159 slice D: retranscribe (the RetranscribeDialog pick's dispatch)
 * pins the dispatchTranscription intent shape on the started service via
 * Robolectric's shadow (the ControlOps suite's nextStartedService idiom;
 * the shadow's startForegroundService delegates to startService, so the
 * foreground enqueue lands in the same recorded list), and ask_probe (the
 * Ask chip's retrieval) rides the real Room through the shared
 * AskTranscriptsViewModel.retrieve the chip's tap runs.
 */
@RunWith(AndroidJUnit4::class)
class TestSpiRowOpsTest {

    private lateinit var db: AppDatabase
    private lateinit var logDao: LogDao
    private lateinit var store: TranscriptTextStore
    private lateinit var fake: FakePreferencesManager
    private lateinit var ops: TestSpiOps
    private lateinit var context: Context

    /** TASK-1335: the mock the log_delete arms pin their arming on; the
     *  deferred pass's own laws live in StagedAudioOrphanSweeperTest. */
    private lateinit var spiOrphanSweeper: com.antivocale.app.data.StagedAudioOrphanSweeper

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
        // TASK-1159 slice D: the retranscribe op validates the chosen backend
        // through the registry the RetranscribeDialog's own list derives
        // from (the catalog is the real bundled asset, the registry the
        // StaticRegistry construction over this test's fake).
        com.antivocale.app.transcription.seedCatalogForTest()
        spiOrphanSweeper = io.mockk.mockk(relaxed = true)
        ops = TestSpiOps(
            fake, ExternalModelStore(fake), stubImporter,
            appContext = context, logDao = logDao, transcriptTextStore = store,
            backendRegistry = com.antivocale.app.transcription.BackendRegistry(
                ExternalModelStore(fake),
                com.antivocale.app.transcription.emptyRecordsProvider()),
            orphanSweeper = spiOrphanSweeper)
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

    /** TASK-1335: a REAL staged file under the Robolectric app's
     *  files/shared_audio, the shape every audio row a share, browse,
     *  voice-note or Tasker run leaves behind. */
    private fun stageClip(name: String): File =
        File(com.antivocale.app.util.SharedAudioHandler.stagedCopyDir(context)
            .apply { mkdirs() }, name)
            .apply { writeText("invented clip bytes $name") }

    @Test
    fun `log_delete single row arms the deferred sweep and keeps the file`() = runBlocking {
        val staged = stageClip("shared_1765773000000_cafebabe.opus")
        seedAudioRow("spidel", staged.absolutePath)

        val json = JSONObject(ops.handle(TestSpiOps.OP_LOG_DELETE, value = "spidel"))

        assertEquals(1, json.getInt("deleted"))
        assertNull("the deletion arm ran", logDao.getById("spidel"))
        // TASK-1335: the op is the History delete's twin arm: it ARMS the
        // deferred orphan sweep and unlinks nothing at deletion time (the
        // premortem's hand-staged fixture and in-flight stories).
        verify(exactly = 1) { spiOrphanSweeper.scheduleAfterRowDeletion() }
        assertTrue("the staged copy waits for the deferred pass", staged.exists())
    }

    @Test
    fun `log_delete planted sweep arms the deferred sweep and keeps the copies`() = runBlocking {
        val staged = stageClip("planted.opus")
        ops.handle(TestSpiOps.OP_LOG, value = "prima riga piantata", entry = staged.absolutePath)
        ops.handle(TestSpiOps.OP_LOG, value = "seconda riga piantata", entry = staged.absolutePath)

        val json = JSONObject(ops.handle(TestSpiOps.OP_LOG_DELETE, value = "planted"))

        assertEquals(2, json.getInt("deleted"))
        verify(exactly = 1) { spiOrphanSweeper.scheduleAfterRowDeletion() }
        assertTrue("the trial rows' copy waits for the deferred pass", staged.exists())
    }

    /** TASK-1159 slice D: an AUDIO row whose file exists on disk, the shape
     *  the retranscribe button gates on. */
    private fun seedAudioRow(id: String, filePath: String?) = runBlocking {
        logDao.insert(LogEntity(
            id = id, timestamp = System.currentTimeMillis(), taskId = "task-$id",
            type = "AUDIO", status = "SUCCESS", result = "prima trascrizione di $id",
            filePath = filePath, prompt = "riassumi la riunione", senderName = "Marco",
            sourcePackageName = "com.whatsapp", originTimestampMs = 1_700_000_000_000L))
    }

    /** The retranscribe family's shared no-effect assertion: an error
     *  envelope must never leave a started service behind. */
    private fun assertNothingDispatched() {
        assertNull(
            "nothing was dispatched",
            shadowOf(context as android.app.Application).nextStartedService)
    }

    @Test
    fun `retranscribe dispatches the dialog pick's intent shape for the chosen backend`() = runBlocking {
        // A REAL file: the op's existence probe is the UI's own guard, and a
        // path that never existed must stay the loud arm (the next test).
        val audio = File.createTempFile("spi-re", ".wav")
        try {
            seedAudioRow("r1", audio.absolutePath)
            fake.saveSherpaModelPath(BuiltInBackendIds.PARAKEET, "/data/models/parakeet")

            val json = JSONObject(ops.handle(
                TestSpiOps.OP_RETRANSCRIBE, value = "r1", entry = BuiltInBackendIds.PARAKEET))

            assertEquals("retranscribe", json.getString("op"))
            assertEquals("r1", json.getString("rowId"))
            assertEquals(BuiltInBackendIds.PARAKEET, json.getString("backendId"))
            assertTrue("the fresh task id is script-identifiable, got: ${json.getString("taskId")}",
                json.getString("taskId").startsWith("spi-re-"))
            assertEquals("Started", json.getString("outcome"))

            // The dispatchTranscription shape pinned on the started service:
            // the audio request type, source, the chosen backend's override,
            // the row's file, prompt, sender and origin stamps, and the fresh
            // task id. The REQUEST_TYPE pin is load-bearing: the service
            // defaults a missing type to "text", rerouting the request.
            val started = shadowOf(context as android.app.Application).nextStartedService
            assertNotNull("the retranscribe enqueue started the service", started)
            assertEquals(InferenceService::class.java.name, started!!.component?.className)
            assertEquals(
                TaskerRequestReceiver.REQUEST_TYPE_AUDIO,
                started.getStringExtra(TaskerRequestReceiver.EXTRA_REQUEST_TYPE))
            assertEquals(
                InferenceService.SOURCE_RETRANSCRIBE,
                started.getStringExtra(InferenceService.EXTRA_SOURCE))
            assertEquals(
                BuiltInBackendIds.PARAKEET,
                started.getStringExtra(InferenceService.EXTRA_BACKEND_OVERRIDE))
            assertEquals(audio.absolutePath,
                started.getStringExtra(TaskerRequestReceiver.EXTRA_FILE_PATH))
            assertEquals("riassumi la riunione",
                started.getStringExtra(TaskerRequestReceiver.EXTRA_PROMPT))
            assertEquals(json.getString("taskId"),
                started.getStringExtra(TaskerRequestReceiver.EXTRA_TASK_ID))
            assertEquals("Marco",
                started.getStringExtra(InferenceService.EXTRA_SENDER_NAME))
            assertEquals(1_700_000_000_000L,
                started.getLongExtra(InferenceService.EXTRA_ORIGIN_TIMESTAMP_MS, -1L))
            // The riders the backend arm never passes must stay absent: a
            // future edit copying the language or identifySpeakers arms in
            // would silently diverge from the RetranscribeDialog pick.
            assertNull(started.getStringExtra(InferenceService.EXTRA_LANGUAGE_OVERRIDE))
            assertNull(started.getStringExtra(InferenceService.EXTRA_SPEAKER_COUNT_HINT))
            assertNull(started.getStringExtra(InferenceService.EXTRA_SPEAKER_LABELS))
        } finally {
            audio.delete()
        }
    }

    @Test
    fun `retranscribe answers the unknown-row error without dispatching`() = runBlocking {
        val json = JSONObject(ops.handle(
            TestSpiOps.OP_RETRANSCRIBE, value = "no-such-row", entry = BuiltInBackendIds.PARAKEET))

        assertTrue(json.getString("error").contains("no row with id 'no-such-row'"))
        assertNothingDispatched()
    }

    @Test
    fun `retranscribe refuses a TEXT row and a row without audio before any dispatch`() = runBlocking {
        logDao.insert(LogEntity(
            id = "t1", timestamp = System.currentTimeMillis(), taskId = "task-t1",
            type = "TEXT", status = "SUCCESS", result = "una nota scritta a mano"))
        seedAudioRow("nofile", null)

        val textRow = JSONObject(ops.handle(
            TestSpiOps.OP_RETRANSCRIBE, value = "t1", entry = BuiltInBackendIds.PARAKEET))
        assertTrue(
            "expected the not-AUDIO error, got: $textRow",
            textRow.getString("error").contains("not AUDIO"))

        val noFileRow = JSONObject(ops.handle(
            TestSpiOps.OP_RETRANSCRIBE, value = "nofile", entry = BuiltInBackendIds.PARAKEET))
        assertTrue(
            "expected the no-file error, got: $noFileRow",
            noFileRow.getString("error").contains("has no audio file"))

        assertNothingDispatched()
    }

    @Test
    fun `retranscribe answers the gone-file error naming the path`() = runBlocking {
        seedAudioRow("gone", "/data/user/0/com.antivocale.app.debug/files/shared_audio/vanished.wav")

        val json = JSONObject(ops.handle(
            TestSpiOps.OP_RETRANSCRIBE, value = "gone", entry = BuiltInBackendIds.PARAKEET))

        assertTrue(
            "expected the gone-file error naming the path, got: $json",
            json.getString("error").contains("vanished.wav"))
        assertNothingDispatched()
    }

    @Test
    fun `retranscribe refuses an unknown backend and an uninstalled one`() = runBlocking {
        val audio = File.createTempFile("spi-re", ".wav")
        try {
            seedAudioRow("r2", audio.absolutePath)

            val unknown = JSONObject(ops.handle(
                TestSpiOps.OP_RETRANSCRIBE, value = "r2", entry = "nope"))
            assertTrue(
                "expected the unknown-backend error, got: $unknown",
                unknown.getString("error").contains("unknown backend id 'nope'"))

            // Installed filter check first, so the uninstalled arm needs the
            // row valid: the registry knows the id but no path is saved.
            val uninstalled = JSONObject(ops.handle(
                TestSpiOps.OP_RETRANSCRIBE, value = "r2", entry = BuiltInBackendIds.PARAKEET))
            assertTrue(
                "expected the not-installed error, got: $uninstalled",
                uninstalled.getString("error").contains("no installed model"))

            assertNothingDispatched()
        } finally {
            audio.delete()
        }
    }

    @Test
    fun `retranscribe answers the registry-required error under a registry-less construction`() = runBlocking {
        // The shared null-under-fakes story: a construction without the
        // registry fails closed into the error envelope, never half-acts.
        val registryLess = TestSpiOps(
            fake, ExternalModelStore(fake), stubImporter,
            appContext = context, logDao = logDao, transcriptTextStore = store)

        val json = JSONObject(registryLess.handle(
            TestSpiOps.OP_RETRANSCRIBE, value = "r0", entry = BuiltInBackendIds.PARAKEET))

        assertEquals("retranscribe", json.getString("op"))
        assertTrue(json.getString("error").contains("backend registry"))
    }

    @Test
    fun `retranscribe answers the missing-extra envelope`() = runBlocking {
        val missingRow = JSONObject(ops.handle(TestSpiOps.OP_RETRANSCRIBE, value = " "))
        assertTrue(missingRow.getString("error").contains("missing 'value' extra"))

        // The entry guard fires before any row lookup, so no row is needed.
        val missingBackend = JSONObject(ops.handle(TestSpiOps.OP_RETRANSCRIBE, value = "r3"))
        assertTrue(
            "expected the missing-entry error naming the rerun arm, got: $missingBackend",
            missingBackend.getString("error").contains("missing 'entry' extra"))
        assertNothingDispatched()
    }

    @Test
    fun `ask_probe answers the gemma-gate error before any retrieval`() = runBlocking {
        // The chip renders only with Gemma configured; the op mirrors the
        // gate, so an unconfigured ask is the error envelope, not a quiet
        // no-op over the user's transcripts.
        val json = JSONObject(ops.handle(TestSpiOps.OP_ASK_PROBE, value = "quando parte aurora?"))

        assertEquals("ask_probe", json.getString("op"))
        assertTrue(
            "expected the no-Gemma error, got: $json",
            json.getString("error").contains("no Gemma model configured"))

        // The blank-question guard is the same envelope family.
        val blank = JSONObject(ops.handle(TestSpiOps.OP_ASK_PROBE, value = " "))
        assertTrue(blank.getString("error").contains("missing 'value' extra"))
    }

    @Test
    fun `ask_probe retrieves the sources and reports the prompt length without the body`() = runBlocking {
        fake.saveModelPath("/data/models/gemma.litertlm")
        seedRow("a1", "il progetto aurora parte sabato mattina", emptyList())
        seedRow("a2", "una riga che non c'entra nulla", emptyList())

        val json = JSONObject(ops.handle(TestSpiOps.OP_ASK_PROBE, value = "quando parte aurora?"))

        assertEquals("ask_probe", json.getString("op"))
        assertEquals("quando parte aurora?", json.getString("question"))
        assertEquals(1, json.getInt("sourceCount"))
        val source = json.getJSONArray("sources").getJSONObject(0)
        assertEquals("a1", source.getString("id"))
        assertTrue(
            "the preview carries the raw stored text, got: ${source.getString("preview")}",
            source.getString("preview").contains("aurora"))
        assertTrue("the grounded prompt was built over the retrieved source",
            json.getInt("promptChars") > 0)
        assertTrue(
            "the ack names the generation limit, got: ${json.getString("note")}",
            json.getString("note").contains("not run"))
        assertFalse(
            "the assembled prompt body must not ride the reply",
            json.toString().contains("Question:"))
    }

    @Test
    fun `ask_probe answers the honest no-matches arm without a prompt`() = runBlocking {
        // The ViewModel's own empty-retrieval arm never builds a prompt; the
        // op mirrors it (promptChars 0), the honest result, not an error.
        fake.saveModelPath("/data/models/gemma.litertlm")
        seedRow("z1", "testo senza termini pertinenti", emptyList())

        val json = JSONObject(ops.handle(TestSpiOps.OP_ASK_PROBE, value = "xyzzy plugh?"))

        assertEquals(0, json.getInt("sourceCount"))
        assertEquals(0, json.getInt("promptChars"))
        assertFalse(json.has("error"))
    }

    @Test
    fun `ask_probe answers the dao-required error under a dao-less construction`() = runBlocking {
        fake.saveModelPath("/data/models/gemma.litertlm")
        val daoLess = TestSpiOps(
            fake, ExternalModelStore(fake), stubImporter, appContext = context)

        val json = JSONObject(daoLess.handle(TestSpiOps.OP_ASK_PROBE, value = "una domanda qualsiasi"))

        assertEquals("ask_probe", json.getString("op"))
        assertTrue(json.getString("error").contains("log dao"))
    }
}
