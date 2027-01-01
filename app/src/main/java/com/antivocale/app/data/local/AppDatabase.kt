package com.antivocale.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory

@Database(
    entities = [LogEntity::class, TranscriptionSessionEntity::class, SessionChunkEntity::class, TranscriptPartEntity::class],
    version = 26,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun logDao(): LogDao

    abstract fun sessionDao(): SessionDao

    abstract fun transcriptPartDao(): TranscriptPartDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        internal val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN sourcePackageName TEXT DEFAULT NULL")
            }
        }

        internal val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN isPartial INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE logs ADD COLUMN failedChunkCount INTEGER NOT NULL DEFAULT 0")
            }
        }

        internal val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN modelName TEXT DEFAULT NULL")
            }
        }

        /** TASK-276 AC3: the raw ASR text kept alongside the polished result. */
        internal val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN rawTranscript TEXT DEFAULT NULL")
            }
        }

        /** TASK-121.4: the AI summary kept alongside the delivered transcript. */
        internal val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN summary TEXT DEFAULT NULL")
            }
        }

        /** TASK-494: why an attended summary attempt produced none. */
        internal val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN summarySkipReason TEXT DEFAULT NULL")
            }
        }

        /** GH #92: the JSON-serialized timed cues of a transcription. */
        internal val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN segments TEXT DEFAULT NULL")
            }
        }

        /** TASK-570: structured failure diagnostics on the ERROR row. */
        internal val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN failureContext TEXT DEFAULT NULL")
            }
        }

        /** TASK-512: processing context of successful runs. */
        internal val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN processingContext TEXT DEFAULT NULL")
            }
        }

        /** TASK-546: the language facts of a run (reported + pinned). */
        internal val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN detectedLanguage TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE logs ADD COLUMN languagePin TEXT DEFAULT NULL")
            }
        }

        /** GH #43: the superseded fast first-pass transcript of two-pass runs. */
        internal val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN firstPassTranscript TEXT DEFAULT NULL")
            }
        }

        /** TASK-736: the voice note's sender label. */
        internal val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN senderName TEXT DEFAULT NULL")
            }
        }

        /** TASK-820 (GH #128): the auto-save outcome, row-scoped. */
        internal val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN savedFolderName TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE logs ADD COLUMN savedFileName TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE logs ADD COLUMN saveFailureReason TEXT DEFAULT NULL")
            }
        }

        /** TASK-842 (GH #157): the duplicate guard's content-hash column + lookup index. */
        internal val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE logs ADD COLUMN switchedToSibling INTEGER NOT NULL DEFAULT 0")
            }
        }

        internal val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN contentHash TEXT DEFAULT NULL")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_logs_contentHash ON logs(contentHash)")
            }
        }

        /**
         * TASK-1037 (GH #190): the resumable-session store. Both tables
         * are fresh (no logs change, no data move); the DDL mirrors the
         * entities exactly because Room validates it at open time.
         */
        internal val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `transcription_sessions` (
                        `taskId` TEXT NOT NULL,
                        `filePath` TEXT NOT NULL,
                        `fileSizeBytes` INTEGER NOT NULL,
                        `fileMtimeMs` INTEGER NOT NULL,
                        `backendId` TEXT NOT NULL,
                        `modelPath` TEXT NOT NULL,
                        `languagePin` TEXT,
                        `prompt` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `sourcePackage` TEXT,
                        `senderName` TEXT,
                        `state` TEXT NOT NULL,
                        `totalOutputSamples` INTEGER,
                        `accumulatedComputeMs` INTEGER NOT NULL,
                        `failedChunkCount` INTEGER NOT NULL,
                        `blankChunkCount` INTEGER NOT NULL,
                        `retriedChunkCount` INTEGER NOT NULL,
                        `crashAtOffsetCount` INTEGER NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        `updatedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`taskId`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `session_chunks` (
                        `taskId` TEXT NOT NULL,
                        `startSample` INTEGER NOT NULL,
                        `endSample` INTEGER NOT NULL,
                        `text` TEXT NOT NULL,
                        `cuesJson` TEXT,
                        `confidence` REAL,
                        `detectedLanguage` TEXT,
                        PRIMARY KEY(`taskId`, `startSample`)
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * TASK-1040: the original-message timestamp column. Nullable, no
         * default: legacy rows and every source without an honest moment
         * stay null (the column is never fabricated downstream).
         */
        internal val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `logs` ADD COLUMN `originTimestampMs` INTEGER")
            }
        }

        /**
         * TASK-1046: the zero-progress park counter. NOT NULL DEFAULT 0:
         * pre-v19 sessions have never seen a no-progress park.
         */
        internal val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `transcription_sessions` ADD COLUMN `noProgressParkCount` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * TASK-1088: the frozen speaker-count hint of the session run.
         * NOT NULL DEFAULT 0: pre-v20 sessions ran without the hint (auto).
         */
        internal val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `transcription_sessions` ADD COLUMN `speakerCountHint` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * TASK-1111: the session-sticky chunk cap. Nullable, no default:
         * null means no decision recorded yet (pre-migration sessions and
         * rows created before the first stint computes the cap); the
         * resumed stint re-derives fresh and ratchets from there.
         */
        internal val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `transcription_sessions` ADD COLUMN `chunkCapSeconds` INTEGER")
            }
        }

        /**
         * TASK-1122 (GH #190): the transcript-parts spill table plus the
         * flag column that selects the storage shape (0 = legacy inline,
         * 1 = prefix + parts; see [TranscriptTextStore] for the reader
         * law). Schema-add only, ZERO data migration: every existing row
         * is already a valid flag-0 legacy-inline row. NOT NULL DEFAULT 0
         * so pre-v22 rows read as inline without a backfill pass.
         */
        internal val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `logs` ADD COLUMN `resultInParts` INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `transcript_parts` (
                        `taskId` TEXT NOT NULL,
                        `partIndex` INTEGER NOT NULL,
                        `text` TEXT NOT NULL,
                        PRIMARY KEY(`taskId`, `partIndex`)
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * TASK-1122 increment 2: the spill widens to the cues payload. Two
         * changes, both schema-add in spirit: (1) transcript_parts gains a
         * `kind` column and widens its PK to (taskId, kind, partIndex) so a
         * text spill and a cues spill of the same row share the table
         * (SQLite cannot alter a PK in place, so the table is recreated and
         * the existing rows copy over as kind 'text': every v22 parts row IS
         * a text row, zero data loss); (2) logs gains the `segmentsInParts`
         * flag (NOT NULL DEFAULT 0: pre-v23 rows read as inline cues, same
         * zero-backfill story as the result flag in 21_22).
         */
        internal val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `transcript_parts_new` (
                        `taskId` TEXT NOT NULL,
                        `kind` TEXT NOT NULL,
                        `partIndex` INTEGER NOT NULL,
                        `text` TEXT NOT NULL,
                        PRIMARY KEY(`taskId`, `kind`, `partIndex`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "INSERT INTO `transcript_parts_new` (`taskId`, `kind`, `partIndex`, `text`) " +
                        "SELECT `taskId`, 'text', `partIndex`, `text` FROM `transcript_parts`")
                db.execSQL("DROP TABLE `transcript_parts`")
                db.execSQL("ALTER TABLE `transcript_parts_new` RENAME TO `transcript_parts`")
                db.execSQL("ALTER TABLE `logs` ADD COLUMN `segmentsInParts` INTEGER NOT NULL DEFAULT 0")
                // The reader seam's taskId lookups (meta reads, the
                // updateRunTerminal guard, the parts cascade) were rowid
                // scans before this; the index makes them seeks.
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_logs_taskId` ON `logs` (`taskId`)")
            }
        }

        /** TASK-1058: why a speaker-labels-on run delivered unlabeled text. */
        internal val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN speakerSkipReason TEXT DEFAULT NULL")
            }
        }

        /**
         * TASK-1316 slice 2: the day-only flag beside the origin moment
         * (form A, the maintainer's one-way-door acceptance). One additive
         * column, NOT NULL DEFAULT 0, no table rewrite, no index: a
         * pre-v25 row never knew the flag, so it reads false and every
         * existing origin stays a full moment.
         */
        internal val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN originDayOnly INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * TASK-1409 B2 (criterion 3): the engine-fallback provenance on the
         * logs row (which backend could not serve the note). One additive
         * nullable TEXT column, no table rewrite, no index: a pre-v26 row
         * reads null, the "no fallback" default.
         */
        internal val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE logs ADD COLUMN engineFallbackFrom TEXT DEFAULT NULL")
            }
        }

        /**
         * The registration [getDatabase] consumes, in chain order. TASK-1096
         * AC2: registration stays two hand-kept lists on purpose (the test's
         * ALL_MIGRATIONS is the independent check that production registered
         * everything); AppDatabaseMigrationTest's drift guard fails when the
         * two diverge, so a migration missing HERE reaches no runtime
         * upgrade path instead of shipping silently.
         */
        internal val REGISTERED_MIGRATIONS: List<Migration> = listOf(
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
            MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
            MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13,
            MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17,
            MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21,
            MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24, MIGRATION_24_25,
            MIGRATION_25_26,
        )

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "anti_vocale_database"
                )
                    // TASK-886: corruption recovery at the connection-open
                    // layer (renames damaged files aside, recreates empty,
                    // records the one-shot ledger the History tab surfaces).
                    .openHelperFactory(
                        CorruptionRecoveringOpenHelperFactory(
                            FrameworkSQLiteOpenHelperFactory(),
                        )
                    )
                    .addMigrations(*REGISTERED_MIGRATIONS.toTypedArray())
                    .build().also { INSTANCE = it }
            }
        }
    }
}
