package com.antivocale.app.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * Proves the v2 -> v3 logs migration (TASK-205) runs cleanly and passes Room's runtime
 * schema validation — the exact check that throws `IllegalStateException: Migration didn't
 * properly handle: LogEntity` when the migration output doesn't match the @Database expectation.
 *
 * The v2 schema is hand-crafted here because `exportSchema` was off at v2, so no v2 schema
 * asset exists. We then open the file with the production [AppDatabase] + its real migrations;
 * Room runs [AppDatabase.MIGRATION_2_3] and validates the result against the v3 entity.
 *
 * What this guards: that MIGRATION_2_3 actually runs, the seed row survives, and Room opens
 * the DB at v3 without throwing — catching broken migration SQL, a missing migration, or
 * entity/migration drift that Room enforces (e.g. a missing column).
 *
 * Calibrated (2026-06-28, after a real device crash): Room 2.7.1 tolerates a column DEFAULT
 * declared in the migration but absent from the entity (it only validates defaults the entity
 * explicitly declares via @ColumnInfo). An earlier revision added @ColumnInfo(defaultValue="0")
 * to LogEntity "for consistency" — that was WRONG: it changed Room's v3 identity hash WITHOUT a
 * version bump, so existing v3 installs (same version, different hash) crashed at startup with
 * "Room cannot verify the data integrity". Reverted. The 06-14 migration as written (entity with
 * Kotlin defaults, no @ColumnInfo) is correct; this test guards that it runs, the row survives,
 * and Room opens at v3.
 */
/** Every migration in order: the chain each test walks grows with each release. */
private val ALL_MIGRATIONS = arrayOf(
    AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4,
    AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7,
    AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10,
    AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13,
    AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15,
    AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18,
    AppDatabase.MIGRATION_18_19, AppDatabase.MIGRATION_19_20,
    AppDatabase.MIGRATION_20_21, AppDatabase.MIGRATION_21_22, AppDatabase.MIGRATION_22_23,
    AppDatabase.MIGRATION_23_24, AppDatabase.MIGRATION_24_25, AppDatabase.MIGRATION_25_26,
)

/** NOT NULL sessions columns the exported schemas declare WITHOUT a SQL
 *  DEFAULT (Room exports Kotlin-defaulted properties that way), keyed by
 *  the schema version that introduced them: the isolated sessions seed
 *  INSERT must name them from their version on, or SQLite rejects the
 *  row. That rejection is the loud drift signal TASK-1096 AC1 wants: a
 *  future NOT NULL sessions column left out of this list fails the seed
 *  immediately instead of quietly validating the wrong pre-state. */
private val SESSIONS_SEED_NOT_NULL = listOf(
    19 to "noProgressParkCount",
    20 to "speakerCountHint",
)

@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {

    private lateinit var context: Context
    private lateinit var dbFile: File
    private var db: AppDatabase? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbFile = context.getDatabasePath(DB_NAME)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
    }

    @After
    fun tearDown() {
        // Room's close() cancels its internal coroutine scope; on Robolectric that surfaces
        // as a benign JobCancellationException. Swallow it so cleanup can't mask the result.
        try { db?.close() } catch (_: Exception) {}
        db = null
        if (dbFile.exists()) dbFile.delete()
        // The TASK-1122 helper fixtures live under their own names; same
        // directory, same cleanup contract.
        File(dbFile.parentFile, "mig-3-23.db").delete()
        File(dbFile.parentFile, "mig-8-23.db").delete()
        File(dbFile.parentFile, "mig-14-23.db").delete()
        File(dbFile.parentFile, "mig-17-23.db").delete()
        File(dbFile.parentFile, "mig-21-23.db").delete()
        File(dbFile.parentFile, "mig-22-23.db").delete()
        File(dbFile.parentFile, "mig-24-25.db").delete()
        File(dbFile.parentFile, "mig-25-26.db").delete()
    }

    @Test
    fun migrate_2_to_3_preservesRowAndPassesSchemaValidation() {
        seedV2Database()

        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        // Opening + querying triggers the full chain and Room's runtime schema validation.
        // If the migration SQL is broken or a column is missing, Room throws here.
        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }

        assertNotNull("Seed row must survive the migration", row)
        assertEquals("task-1", row!!.taskId)
        assertEquals("SUCCESS", row.status)
        // Columns added by MIGRATION_2_3 default to 0/false for pre-existing rows.
        assertFalse("isPartial should default to false for a v2 row", row.isPartial)
        assertEquals(0, row.failedChunkCount)
        // Column added by MIGRATION_3_4 defaults to NULL for pre-existing rows (GH #45).
        assertNull("modelName should default to null for a v2 row", row.modelName)
    }

    /** MIGRATION_3_4 (GH #45) must run and preserve rows. */
    @Test
    fun migrate_3_to_4_preservesRowAndPassesSchemaValidation() {
        // Seed a v3 database by running the 2->3 chain first, then 3->4 on top.
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("modelName must be null after the v4 migration for old rows", row!!.modelName)
    }

    /** MIGRATION_4_5 (TASK-276 AC3) must run and preserve rows. */
    @Test
    fun migrate_4_to_5_preservesRowAndPassesSchemaValidation() {
        // Seed a v2 database, then run the full chain 1->5 on top.
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("rawTranscript must be null after the v5 migration for old rows", row!!.rawTranscript)

        // Round-trip: a row carrying the new column survives write + read.
        // The entity is built directly: the seeded legacy type 'TRANSCRIPTION'
        // predates the TEXT/AUDIO enum and does not round-trip toLogEntry().
        runBlocking {
            db!!.logDao().update(row.copy(
                rawTranscript = "привет как дела", result = "Привет, как дела?"))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }!!
        // The heavy columns left the lean getByTaskId projection (TASK-1130
        // round); preservation is asserted through the reads that name them.
        assertEquals("привет как дела",
            runBlocking { db!!.logDao().rawTranscriptSlice(updated.id, 1, 100) })
        assertEquals("Привет, как дела?", updated.result)
    }

    /** MIGRATION_5_6 (TASK-121.4) must run and preserve rows. */
    @Test
    fun migrate_5_to_6_preservesRowAndPassesSchemaValidation() {
        // Seed a v2 database, then run the full chain 1->6 on top.
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("summary must be null after the v6 migration for old rows", row!!.summary)

        // Round-trip: a row carrying the new column survives write + read
        // (same direct-entity note as the 4->5 test above).
        runBlocking {
            db!!.logDao().update(row.copy(
                result = "lunghissima trascrizione", summary = "Riassunto breve."))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("Riassunto breve.", updated!!.summary)
        assertEquals("lunghissima trascrizione", updated.result)
    }

    /** MIGRATION_6_7 (TASK-494) must run, preserve rows, and default null. */
    @Test
    fun migrate_6_to_7_preservesRowAndPassesSchemaValidation() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("skip reason must default null for pre-v7 rows", row!!.summarySkipReason)

        runBlocking {
            db!!.logDao().update(row.copy(
                result = "trascrizione lunga", summarySkipReason = "guards"))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("guards", updated!!.summarySkipReason)
    }

    /** MIGRATION_23_24 (TASK-1058) must run, preserve rows, and default null. */
    @Test
    fun migrate_23_to_24_preservesRowAndPassesSchemaValidation() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("speaker skip reason must default null for pre-v24 rows",
            row!!.speakerSkipReason)

        runBlocking {
            db!!.logDao().update(row.copy(
                result = "trascrizione lunga", speakerSkipReason = "no_timeline"))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("no_timeline", updated!!.speakerSkipReason)
    }

    /**
     * MIGRATION_24_25 (TASK-1316 slice 2) must run, preserve rows, and
     * default the day-only flag false. The fixture is a REAL v24 file
     * built from the exported 24.json with a row whose originTimestampMs
     * already carries a value (the column exists since 17_18): the 24->25
     * hop must keep it verbatim while originDayOnly reads its DEFAULT 0
     * (a v24 row never knew the flag).
     */
    @Test
    fun migrate_24_to_25_preservesRowAndPassesSchemaValidation() {
        createAtExportedVersion("mig-24-25.db", 24)
        FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(context.getDatabasePath("mig-24-25.db").absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(24) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build())
            .let { helper ->
                helper.writableDatabase.use { raw ->
                    // The v24 NOT NULL-without-default columns must be named
                    // (isPartial, failedChunkCount since v3; switchedToSibling
                    // since v16; resultInParts since v22; segmentsInParts
                    // since v23), mirroring seedLegacyRows's rule for this
                    // version band.
                    raw.execSQL(
                        "INSERT INTO logs (id, timestamp, taskId, type, status, prompt, result, " +
                            "durationMs, audioDurationSeconds, isPartial, failedChunkCount, " +
                            "switchedToSibling, resultInParts, segmentsInParts, originTimestampMs) VALUES " +
                            "('origin-1', 1006, 't-origin', 'AUDIO', 'SUCCESS', '', 'testo', 5, 1.0, 0, 0, 0, 0, 0, 1760000000000)")
                }
                helper.close()
            }
        db = Room.databaseBuilder(context, AppDatabase::class.java, "mig-24-25.db")
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("t-origin") }
        assertNotNull("the v24 row must survive the 24->25 hop", row)
        assertEquals("the existing origin moment must survive verbatim",
            1_760_000_000_000L, row!!.originTimestampMs)
        assertFalse("originDayOnly must default false for pre-v25 rows", row.originDayOnly)

        runBlocking {
            db!!.logDao().update(row.copy(originDayOnly = true))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("t-origin") }
        assertTrue("the flag round-trips after the migration", updated!!.originDayOnly)
    }

    /**
     * MIGRATION_25_26 (TASK-1409 B2) must run, preserve rows, and default
     * the engine-fallback provenance null. Same real-exported-schema fixture
     * shape as the 24->25 hop: a v25 row that already carries an origin
     * moment must survive verbatim while engineFallbackFrom reads its
     * DEFAULT NULL (a v25 row was never an engine-fallback row).
     */
    @Test
    fun migrate_25_to_26_preservesRowAndPassesSchemaValidation() {
        createAtExportedVersion("mig-25-26.db", 25)
        FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(context.getDatabasePath("mig-25-26.db").absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(25) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build())
            .let { helper ->
                helper.writableDatabase.use { raw ->
                    raw.execSQL(
                        "INSERT INTO logs (id, timestamp, taskId, type, status, prompt, result, " +
                            "durationMs, audioDurationSeconds, isPartial, failedChunkCount, " +
                            "switchedToSibling, resultInParts, segmentsInParts, originDayOnly) VALUES " +
                            "('fallback-1', 1007, 't-fallback', 'AUDIO', 'SUCCESS', '', 'testo', 5, 1.0, 0, 0, 0, 0, 0, 0)")
                }
                helper.close()
            }
        db = Room.databaseBuilder(context, AppDatabase::class.java, "mig-25-26.db")
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("t-fallback") }
        assertNotNull("the v25 row must survive the 25->26 hop", row)
        assertNull("engineFallbackFrom must default null for pre-v26 rows",
            row!!.engineFallbackFrom)

        runBlocking {
            db!!.logDao().update(row.copy(engineFallbackFrom = "tinyasr"))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("t-fallback") }
        assertEquals("the provenance round-trips after the migration",
            "tinyasr", updated!!.engineFallbackFrom)
    }

    /** MIGRATION_7_8 (GH #92) must run, preserve rows, and default null. */
    @Test
    fun migrate_7_to_8_preservesRowAndPassesSchemaValidation() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("segments must default null for pre-v8 rows", row!!.segments)

        runBlocking {
            db!!.logDao().update(row.copy(
                result = "trascrizione lunga",
                segments = "[{\"startMs\":0,\"endMs\":4000,\"text\":\"ciao\"}]"))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals(
            "[{\"startMs\":0,\"endMs\":4000,\"text\":\"ciao\"}]",
            runBlocking { db!!.logDao().getSegmentsMetaByTaskId("task-1") }!!.segments
        )
    }

    /** MIGRATION_8_9 (TASK-570) must run, preserve rows, and default null. */
    @Test
    fun migrate_8_to_9_preservesRowAndPassesSchemaValidation() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("failureContext must default null for pre-v9 rows", row!!.failureContext)

        runBlocking {
            db!!.logDao().update(row.copy(status = "ERROR",
                failureContext = """{"errorClass":"PipelineFailure","decodedSeconds":1380.0}"""))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("PipelineFailure",
            FailureContextJson.fromJson(updated!!.failureContext)!!.errorClass)
    }

    /** MIGRATION_9_10 (TASK-512) must run, preserve rows, and default null. */
    @Test
    fun migrate_9_to_10_preservesRowAndPassesSchemaValidation() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("processingContext must default null for pre-v10 rows", row!!.processingContext)

        runBlocking {
            db!!.logDao().update(row.copy(status = "SUCCESS",
                processingContext = """{"decodePath":"pipeline","totalChunks":157,"chunkCapSeconds":60}"""))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("pipeline",
            ProcessingContextConverter.fromJson(updated!!.processingContext)!!.decodePath)
    }

    /** MIGRATION_10_11 (TASK-546) must run, preserve rows, and default null. */
    @Test
    fun migrate_10_to_11_preservesRowAndPassesSchemaValidation() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("detectedLanguage must default null for pre-v11 rows", row!!.detectedLanguage)
        assertNull("languagePin must default null for pre-v11 rows", row.languagePin)

        runBlocking {
            db!!.logDao().update(row.copy(detectedLanguage = "en", languagePin = "auto"))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("en", updated!!.detectedLanguage)
        assertEquals("auto", updated.languagePin)
    }

    /**
     * TASK-820 (GH #128): v14 adds the three save-outcome columns; pre-v14
     * rows must read as "no save ran" (all null), and the row-scoped setter
     * the completion paths call must persist through the entity mapping.
     */
    @Test
    fun migrate_13_to_14_addsSaveOutcomeColumns_andSetterPersists() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("savedFolderName defaults null pre-v14", row!!.savedFolderName)
        assertNull("savedFileName defaults null pre-v14", row.savedFileName)
        assertNull("saveFailureReason defaults null pre-v14", row.saveFailureReason)

        runBlocking {
            db!!.logDao().setSaveOutcome("task-1", "Download", "note.srt", null)
        }
        val saved = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("Download", saved!!.savedFolderName)
        assertEquals("note.srt", saved.savedFileName)
        assertNull(saved.saveFailureReason)

        runBlocking {
            db!!.logDao().setSaveOutcome("task-1", null, null, "permission revoked")
        }
        val failed = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNull(failed!!.savedFolderName)
        assertEquals("permission revoked", failed.saveFailureReason)
    }

    /**
     * TASK-1037 (GH #190): v17 adds the two session tables; the logs table
     * is untouched. Opening the migrated database passes Room's runtime
     * schema validation (the exact check that throws when a CREATE TABLE
     * drifts from the entity), and the DAO round-trip proves both tables
     * are usable at v17 with rows readable through the entities.
     */
    @Test
    fun migrate_16_to_17_createsSessionTables_andPassesSchemaValidation() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull("The logs row must survive the v17 migration", row)

        runBlocking {
            db!!.sessionDao().upsertSession(
                TranscriptionSessionEntity(
                    taskId = "task-1",
                    filePath = "/data/shared_audio/note.m4a",
                    fileSizeBytes = 1024L,
                    fileMtimeMs = 42L,
                    backendId = "parakeet",
                    modelPath = "/models/parakeet-tdt",
                    source = "SHARE",
                    state = TranscriptionSessionEntity.STATE_ACTIVE,
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            )
            db!!.sessionDao().insertChunk(
                SessionChunkEntity(
                    taskId = "task-1",
                    startSample = 0L,
                    endSample = 160_000L,
                    text = "primo pezzo",
                )
            )
        }
        assertEquals(160_000L, runBlocking { db!!.sessionDao().contiguousPrefixEnd("task-1") })
    }

    /**
     * TASK-1046: the noProgressParkCount default for pre-v19 rows. The
     * migration KDoc claims "pre-v19 sessions have never seen a
     * no-progress park"; this pins it against the REAL v18 column set
     * (the 18.json schema DDL), seeded through the shared helper so the
     * ALTER runs in isolation, not behind Room's full opening chain:
     * a v18-shaped parked row survives MIGRATION_18_19 reading 0. A future
     * edit that flips the DEFAULT or drops the NOT NULL clause fails here
     * instead of silently pre-arming the resume gate on every upgrade.
     */
    @Test
    fun migrate_18_to_19_defaultsNoProgressParkCountToZero() {
        migrateIsolatedSessions(18, AppDatabase.MIGRATION_18_19) { raw ->
            raw.query(
                "SELECT noProgressParkCount FROM transcription_sessions " +
                    "WHERE taskId = '$SESSIONS_SEED_TASK_ID'").use { c ->
                assertTrue("the seed row must survive the ALTER", c.moveToFirst())
                assertEquals("pre-v19 sessions read zero no-progress parks", 0, c.getInt(0))
            }
        }
    }

    /** MIGRATION_19_20 (TASK-1088) must run, preserve rows, and default the hint to auto. */
    @Test
    fun migrate_19_to_20_defaultsSpeakerCountHintToZero() {
        migrateIsolatedSessions(19, AppDatabase.MIGRATION_19_20) { raw ->
            raw.query(
                "SELECT speakerCountHint FROM transcription_sessions " +
                    "WHERE taskId = '$SESSIONS_SEED_TASK_ID'").use { c ->
                assertTrue("the seed row must survive the ALTER", c.moveToFirst())
                assertEquals("pre-v20 sessions read zero hint (auto)", 0, c.getInt(0))
            }
        }
    }

    /**
     * TASK-1096 AC2: registration is deliberately TWO hand-kept lists.
     * Single-sourcing them (tests consuming AppDatabase.REGISTERED_MIGRATIONS
     * directly) would lose the only independent check that production
     * registered everything: a migration missing from one shared list would
     * weaken both sites at once. This guard fails the moment the lists
     * diverge instead: a migration missing from REGISTERED_MIGRATIONS reaches
     * no runtime upgrade path (real-device upgrades crash), while one missing
     * from ALL_MIGRATIONS silently narrows what the test chain validates.
     * Compared as exact sequences because the order is load-bearing too
     * (migrateTo23 walks the chain in list order). Head and mid-chain double
     * omissions (a migration missing from BOTH lists) need the assertions
     * below: the oldest seeded fixture is v2, so a dropped MIGRATION_1_2
     * would otherwise ship silently; the tail needs none, because every
     * Room-open test walks the chain to the @Database version.
     */
    @Test
    fun migrationRegistration_testChainMatchesProductionWithoutDrift() {
        val production = AppDatabase.REGISTERED_MIGRATIONS
            .map { it.startVersion to it.endVersion }
        val testChain = ALL_MIGRATIONS
            .map { it.startVersion to it.endVersion }
        assertEquals(
            "REGISTERED_MIGRATIONS and the test ALL_MIGRATIONS drifted: a migration " +
                "registered in only one list either breaks runtime upgrades (missing in " +
                "production) or silently narrows test validation (missing in tests); " +
                "a pure reordering also fails here because migrateTo23 walks the chain " +
                "in list order",
            production, testChain)
        assertEquals("the chain must start at schema v1", 1, testChain.first().first)
        testChain.zipWithNext().forEach { (previous, next) ->
            assertEquals(
                "the migration chain has a gap: no migration starts at ${previous.second}",
                previous.second, next.first)
        }
    }

    /** A fresh v3 DB (no migration) must also be internally consistent with the entity. */
    @Test
    fun fresh_v3_database_isConsistent() {        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        runBlocking {
            db!!.logDao().insert(
                sampleLog(id = "fresh-1", taskId = "task-fresh", isPartial = true, failedChunkCount = 2)
            )
        }
        val row = runBlocking { db!!.logDao().getByTaskId("task-fresh") }

        assertNotNull(row)
        assertEquals(true, row!!.isPartial)
        assertEquals(2, row.failedChunkCount)
    }

    // ---- TASK-1122 (GH #190): legacy-inline fixtures at the EXPORTED
    // schemas, migrated to v22 through the real chain. The 900KB fixture
    // is the honest upper bound of pre-parts rows; the 1.13.x crash
    // shapes (ERROR + isPartial + failureContext; SUCCESS with null
    // segments) and the v17+ PAUSED row pin the states a real device
    // upgrades from. Every row must come out byte-identical, flag 0
    // (legacy inline), readable through the parts seam unchanged.
    //
    // Fixture base: the DDL is read from the EXPORTED schema JSONs
    // (entities + indices verbatim, ${TABLE_NAME} expanded), not
    // hand-copied SQL. MigrationTestHelper's asset plumbing does not
    // reach AGP 9's unit-test package (the local-test APK carries only
    // the main variant's assets), so the schemas come off the repo tree
    // through RepoFiles instead; Room's open-time schema validation at
    // v22 below is the same check runMigrationsAndValidate would make.

    /** A deterministic ~900KB text with a distinguishable head and tail. */
    private fun bigLegacyText(): String =
        "HEAD-" + "a".repeat(899_990) + "-TAIL"

    /** Creates an empty version-N database from the exported N.json. */
    private fun createAtExportedVersion(name: String, version: Int) {
        val schema = org.json.JSONObject(
            com.antivocale.app.testing.RepoFiles.readText(
                "schemas/com.antivocale.app.data.local.AppDatabase/$version.json"))
            .getJSONObject("database")
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(context.getDatabasePath(name).absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val entities = schema.getJSONArray("entities")
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            db.execSQL(entity.getString("createSql")
                                .replace("\${TABLE_NAME}", entity.getString("tableName")))
                            val indices = entity.optJSONArray("indices") ?: continue
                            for (j in 0 until indices.length()) {
                                val index = indices.getJSONObject(j)
                                db.execSQL(index.getString("createSql")
                                    .replace("\${TABLE_NAME}", entity.getString("tableName")))
                            }
                        }
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build())
        helper.writableDatabase.use { raw ->
            raw.execSQL("PRAGMA user_version = $version")
        }
        helper.close()
    }

    /** Seeds one small and one 900KB legacy row into the version-N schema
     *  (columns present at every version under test), plus the version's
     *  extra shapes when the schema has the columns. Every INSERT carries
     *  the NOT NULL-without-default columns the version's schema has
     *  (isPartial and failedChunkCount since v3, switchedToSibling since
     *  v16). */
    private fun seedLegacyRows(db: SupportSQLiteDatabase, version: Int) {
        val notNull = if (version >= 16) ", isPartial, failedChunkCount, switchedToSibling" else ", isPartial, failedChunkCount"
        val notNullValues = if (version >= 16) ", 0, 0, 0" else ", 0, 0"
        // v22 declares the spill flag NOT NULL without a SQL DEFAULT (Room
        // writes Kotlin-defaulted booleans that way), so a v22 seed INSERT
        // must name it; the ALTER-added 21_22 column carries DEFAULT 0 and
        // every earlier version omits it.
        val spillFlag = if (version >= 22) ", resultInParts" else ""
        val spillFlagValue = if (version >= 22) ", 0" else ""
        db.execSQL(
            "INSERT INTO logs (id, timestamp, taskId, type, status, prompt, result, durationMs, audioDurationSeconds$notNull$spillFlag) VALUES " +
                "('small-1', 1001, 't-small', 'AUDIO', 'SUCCESS', '', 'ciao piccolo', 42, 1.5$notNullValues$spillFlagValue)")
        db.execSQL(
            "INSERT INTO logs (id, timestamp, taskId, type, status, prompt, result, durationMs, audioDurationSeconds$notNull$spillFlag) VALUES " +
                "('big-1', 1002, 't-big', 'AUDIO', 'SUCCESS', '', '${bigLegacyText().replace("'", "''")}', 4200, 3600.0$notNullValues$spillFlagValue)")
        if (version >= 9) {
            // 1.13.x crash shape 1: a partial ERROR row with diagnostics.
            db.execSQL(
                "INSERT INTO logs (id, timestamp, taskId, type, status, prompt, result, durationMs, audioDurationSeconds, isPartial, failedChunkCount${
                    if (version >= 16) ", switchedToSibling" else ""}$spillFlag, failureContext) VALUES " +
                    "('crash-err', 1003, 't-crash-err', 'AUDIO', 'ERROR', '', 'salvaged prefix', 99, 60.0, 1, 2${
                        if (version >= 16) ", 0" else ""}$spillFlagValue, '{\"errorClass\":\"PipelineFailure\",\"decodedSeconds\":1380.0}')")
            // 1.13.x crash shape 2: SUCCESS with null segments.
            db.execSQL(
                "INSERT INTO logs (id, timestamp, taskId, type, status, prompt, result, durationMs, audioDurationSeconds, isPartial, failedChunkCount${
                    if (version >= 16) ", switchedToSibling" else ""}$spillFlag, segments) VALUES " +
                    "('crash-ok', 1004, 't-crash-ok', 'AUDIO', 'SUCCESS', '', 'survived run', 7, 30.0, 0, 0${
                        if (version >= 16) ", 0" else ""}$spillFlagValue, NULL)")
        }
        if (version >= 17) {
            db.execSQL(
                "INSERT INTO logs (id, timestamp, taskId, type, status, prompt, result, durationMs, audioDurationSeconds$notNull$spillFlag) VALUES " +
                    "('paused-1', 1005, 't-paused', 'AUDIO', 'PAUSED', '', 'interim text of a parked run', 5, 120.0$notNullValues$spillFlagValue)")
        }
    }

    /** Reopens the version-N file with the framework helper for seeding,
     *  then runs the REAL migration chain to 23 and opens Room on the
     *  result (open-time validation included). [preSeed] writes extra
     *  shapes (e.g. v22 transcript_parts rows) before the chain runs. */
    private fun migrateTo23(
        name: String,
        version: Int,
        vararg chain: Migration,
        preSeed: (SupportSQLiteDatabase) -> Unit = {},
    ) {
        FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(context.getDatabasePath(name).absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build())
            .let { helper ->
                helper.writableDatabase.use { raw ->
                    seedLegacyRows(raw, version)
                    preSeed(raw)
                }
                helper.close()
            }
        FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(context.getDatabasePath(name).absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(23) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                        // TASK-1058: stop at 23. ALL_MIGRATIONS now grows
                        // past this helper's target, and a chain that ran
                        // 23_24 here would collide with Room's own 23_24 at
                        // the open below (duplicate column).
                        chain.filter { it.startVersion >= oldVersion && it.endVersion <= 23 }
                            .forEach { it.migrate(db) }
                    }
                })
                .build())
            .let { helper ->
                helper.writableDatabase.use { raw ->
                    org.junit.Assert.assertEquals("user_version lands at 23", 23, raw.query("PRAGMA user_version").use { c -> c.moveToFirst(); c.getInt(0) })
                }
                helper.close()
            }
        db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .allowMainThreadQueries()
            .addMigrations(*ALL_MIGRATIONS)
            .build()
    }

    private fun assertLegacyRowsSurvive(expectedPaused: Boolean, crashShapes: Boolean) = runBlocking {
        val store = TranscriptTextStore(db!!, db!!.logDao(), db!!.transcriptPartDao())
        assertEquals("ciao piccolo", store.fullTextOf("t-small"))
        assertEquals(bigLegacyText(), store.fullTextOf("t-big"))
        assertFalse("legacy rows are flag 0 (inline)", db!!.logDao().getResultMetaByTaskId("t-big")!!.resultInParts)
        if (crashShapes) {
            assertEquals("salvaged prefix", store.fullTextOf("t-crash-err"))
            assertEquals("survived run", store.fullTextOf("t-crash-ok"))
        }
        if (expectedPaused) {
            assertEquals("interim text of a parked run", store.fullTextOf("t-paused"))
        }
    }

    @Test
    fun migrate_3_to_23_legacyInlineRowsStayByteIdentical() {
        createAtExportedVersion("mig-3-23.db", 3)
        migrateTo23("mig-3-23.db", 3, *ALL_MIGRATIONS)
        assertLegacyRowsSurvive(expectedPaused = false, crashShapes = false)
    }

    @Test
    fun migrate_8_to_23_legacyInlineRowsStayByteIdentical() {
        createAtExportedVersion("mig-8-23.db", 8)
        migrateTo23("mig-8-23.db", 8, *ALL_MIGRATIONS)
        assertLegacyRowsSurvive(expectedPaused = false, crashShapes = false)
    }

    @Test
    fun migrate_14_to_23_crashShapesAndLegacyInlineSurvive() {
        createAtExportedVersion("mig-14-23.db", 14)
        migrateTo23("mig-14-23.db", 14, *ALL_MIGRATIONS)
        assertLegacyRowsSurvive(expectedPaused = false, crashShapes = true)
    }

    @Test
    fun migrate_17_to_23_pausedRowSurvives() {
        createAtExportedVersion("mig-17-23.db", 17)
        migrateTo23("mig-17-23.db", 17, *ALL_MIGRATIONS)
        assertLegacyRowsSurvive(expectedPaused = true, crashShapes = true)
    }

    @Test
    fun migrate_21_to_23_orphanPartsAreInvisibleAndLazilyDeleted() {
        createAtExportedVersion("mig-21-23.db", 21)
        migrateTo23("mig-21-23.db", 21, AppDatabase.MIGRATION_21_22, AppDatabase.MIGRATION_22_23)
        runBlocking {
            val partsDao = db!!.transcriptPartDao()
            // A torn state a crash could leave behind: parts rows under a
            // flag-0 row (the flag, not the table, decides the shape).
            partsDao.insertAll(listOf(
                TranscriptPartEntity("t-big", TranscriptPartEntity.KIND_TEXT, 0, "orphan slice one"),
                TranscriptPartEntity("t-big", TranscriptPartEntity.KIND_TEXT, 1, "orphan slice two")))
            val store = TranscriptTextStore(db!!, db!!.logDao(), partsDao)
            assertEquals("orphan parts under a flag-0 row are invisible: the inline text is the whole text",
                bigLegacyText(), store.fullTextOf("t-big"))
            assertEquals("the reader law lazily deletes the orphans on first read",
                0, partsDao.countByTaskId("t-big"))
        }
    }

    @Test
    fun migrate_22_to_23_partsRowsCopyAsTextKindAndTheCuesFlagDefaultsInline() {
        createAtExportedVersion("mig-22-23.db", 22)
        migrateTo23("mig-22-23.db", 22, AppDatabase.MIGRATION_22_23,
            preSeed = { raw ->
                // A v22 parts row (no kind column yet): every v22 slice is
                // a text slice, and the migration must say so, or the
                // reader law loses the spilled tail of an increment-1
                // nightly install.
                raw.execSQL(
                    "INSERT INTO transcript_parts (taskId, partIndex, text) VALUES " +
                        "('t-big', 0, 'the spilled remainder of an increment-1 row')")
            })
        runBlocking {
            val row = db!!.logDao().getResultMetaByTaskId("t-big")!!
            assertFalse("pre-v23 rows read as inline cues (no backfill)",
                row.resultInParts)
            assertFalse(db!!.logDao().getSegmentsMetaByTaskId("t-big")!!.segmentsInParts)
            val parts = db!!.transcriptPartDao().byTaskId("t-big", TranscriptPartEntity.KIND_TEXT)
            assertEquals("the v22 slice survives under the text kind",
                listOf("the spilled remainder of an increment-1 row"), parts.map { it.text })
            assertEquals("no cue slices are fabricated",
                0, db!!.transcriptPartDao().countByTaskId("t-big", TranscriptPartEntity.KIND_CUES))
        }
    }

    /**
     * TASK-1096 AC1: the shared scaffold for sessions ALTER migration tests
     * (the seedV2Database precedent, per version; the TASK-1122 fixture-base
     * rule: the DDL is the exported schema's, never hand-copied SQL).
     * createAtExportedVersion builds the version-N database verbatim from
     * N.json; this helper reopens it through the framework helper, seeds
     * one PAUSED_SYSTEM row, and runs [migration] alone so the ALTER
     * executes in isolation, not behind Room's opening chain; [assertions]
     * receive the raw database. A future sessions ALTER migration test is
     * one call to this plus its own assertions; SESSIONS_SEED_NOT_NULL
     * grows only when the new column is NOT NULL without a SQL DEFAULT.
     */
    private fun migrateIsolatedSessions(
        version: Int,
        migration: Migration,
        assertions: (SupportSQLiteDatabase) -> Unit,
    ) {
        createAtExportedVersion(DB_NAME, version)
        val seedNotNull = SESSIONS_SEED_NOT_NULL.filter { it.first <= version }
        val notNullColumns = seedNotNull.joinToString("") { ", ${it.second}" }
        val notNullValues = seedNotNull.joinToString("") { ", 0" }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build())
        val raw = helper.writableDatabase
        try {
            raw.execSQL(
                "INSERT INTO transcription_sessions (taskId, filePath, fileSizeBytes, " +
                    "fileMtimeMs, backendId, modelPath, prompt, source, state, " +
                    "accumulatedComputeMs, failedChunkCount, blankChunkCount, retriedChunkCount, " +
                    "crashAtOffsetCount, createdAtMs, updatedAtMs$notNullColumns) VALUES " +
                    "('$SESSIONS_SEED_TASK_ID', '/x/a.m4a', 1, 2, 'whisper', '/m', '', 'share', 'PAUSED_SYSTEM', " +
                    "0, 0, 0, 0, 0, 1, 1$notNullValues)")
            migration.migrate(raw)
            assertions(raw)
        } finally {
            helper.close()
        }
    }

    /**
     * Builds the pre-v3 schema directly via SQLite: the 12 columns LogEntity had before
     * isPartial/failedChunkCount were added, plus the timestamp index Room expects.
     */
    private fun seedV2Database() {
        val sql = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        sql.execSQL(
            """
            CREATE TABLE logs (
                id TEXT NOT NULL,
                timestamp INTEGER NOT NULL,
                taskId TEXT NOT NULL,
                type TEXT NOT NULL,
                status TEXT NOT NULL,
                prompt TEXT NOT NULL,
                result TEXT NOT NULL,
                errorMessage TEXT,
                durationMs INTEGER NOT NULL,
                filePath TEXT,
                audioDurationSeconds REAL NOT NULL,
                sourcePackageName TEXT,
                PRIMARY KEY(id)
            )
            """.trimIndent()
        )
        sql.execSQL("CREATE INDEX index_logs_timestamp ON logs(timestamp)")
        sql.execSQL(
            "INSERT INTO logs (id, timestamp, taskId, type, status, prompt, result, durationMs, audioDurationSeconds) " +
                "VALUES ('log-1', 1700000000000, 'task-1', 'TRANSCRIPTION', 'SUCCESS', '', 'ciao', 1234, 5.0)"
        )
        sql.version = 2
        sql.close()
    }

    private fun sampleLog(id: String, taskId: String, isPartial: Boolean, failedChunkCount: Int) = LogEntity(
        id = id,
        timestamp = 1700000000000,
        taskId = taskId,
        type = "TRANSCRIPTION",
        status = "SUCCESS",
        result = "ciao",
        isPartial = isPartial,
        failedChunkCount = failedChunkCount
    )

    companion object {
        private const val DB_NAME = "migration-test.db"

        /** The one parked row every isolated sessions migration test walks. */
        private const val SESSIONS_SEED_TASK_ID = "seed-1"
    }
}
