package com.example.data

import android.content.Context
import android.util.Log
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.BuildConfig
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

@Database(
    entities = [
        Project::class,
        Word::class,
        Speaker::class,
        SpeakerRecording::class,
        SpeakerWordNote::class
    ],
    version = 9,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun projectDao(): ProjectDao
    abstract fun wordDao(): WordDao
    abstract fun speakerDao(): SpeakerDao
    abstract fun speakerRecordingDao(): SpeakerRecordingDao
    abstract fun speakerWordNoteDao(): SpeakerWordNoteDao

    companion object {
        private const val TAG = "AppDatabase"
        private const val DB_NAME = "phonetics_recording_database"
        const val CURRENT_DB_VERSION = 9

        @Volatile
        private var INSTANCE: AppDatabase? = null

        internal val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE speakers ADD COLUMN groupName TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE projects ADD COLUMN speakerGroupName TEXT NOT NULL DEFAULT ''")
            }
        }

        internal val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE words ADD COLUMN speakerNote TEXT NOT NULL DEFAULT ''")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `speaker_word_notes` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `wordId` INTEGER NOT NULL,
                        `speakerId` INTEGER NOT NULL,
                        `note` TEXT NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        FOREIGN KEY(`wordId`) REFERENCES `words`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`speakerId`) REFERENCES `speakers`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_speaker_word_notes_wordId` ON `speaker_word_notes` (`wordId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_speaker_word_notes_speakerId` ON `speaker_word_notes` (`speakerId`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_speaker_word_notes_wordId_speakerId` ON `speaker_word_notes` (`wordId`, `speakerId`)")
            }
        }

        internal val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE projects ADD COLUMN enablePicturePrompts INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE words ADD COLUMN imagePath TEXT NOT NULL DEFAULT ''")
            }
        }

        internal val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE projects ADD COLUMN assignedSpeakerIds TEXT NOT NULL DEFAULT ''")
            }
        }

        internal val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_words_projectId_originalIndex` ON `words` (`projectId`, `originalIndex`)")
                db.execSQL("DROP INDEX IF EXISTS `index_words_projectId`")
                db.execSQL("DROP INDEX IF EXISTS `index_speaker_recordings_wordId`")
                db.execSQL("DROP INDEX IF EXISTS `index_speaker_word_notes_wordId`")
            }
        }

        /**
         * Reads SQLite's 4-byte big-endian `user_version` header (offset 60..63) without opening or locking the DB.
         * Returns `null` if the file is absent, unreadable, or not a valid SQLite 3 database file.
         */
        private fun readSqliteUserVersion(dbFile: File): Int? {
            if (!dbFile.isFile || dbFile.length() < 100L) return null
            return runCatching {
                val header = ByteArray(64)
                FileInputStream(dbFile).use { fis ->
                    var read = 0
                    while (read < header.size) {
                        val n = fis.read(header, read, header.size - read)
                        if (n <= 0) return@runCatching null
                        read += n
                    }
                }
                val magic = String(header, 0, 15, Charsets.US_ASCII)
                if (magic != "SQLite format 3") return@runCatching null
                ByteBuffer.wrap(header, 60, 4).order(ByteOrder.BIG_ENDIAN).int
            }.getOrNull()
        }

        /**
         * Takes a pre-upgrade safety snapshot of the SQLite database (plus WAL/SHM sidecars) into
         * `filesDir/db_backup/` whenever an existing database file has a schema version differing from
         * [CURRENT_DB_VERSION], preventing irrecoverable data loss on unexpected schema mismatch in Release builds.
         */
        private fun backupDatabaseBeforeUpgradeIfNeeded(appContext: Context) {
            runCatching {
                val dbFile = appContext.getDatabasePath(DB_NAME) ?: return
                if (!dbFile.isFile || dbFile.length() < 100L) return
                val existingVersion = readSqliteUserVersion(dbFile) ?: return
                if (existingVersion == CURRENT_DB_VERSION) return

                val backupRoot = File(appContext.filesDir, "db_backup").apply { mkdirs() }
                val snapshotDir = File(
                    backupRoot,
                    "pre_v${CURRENT_DB_VERSION}_from_v${existingVersion}_${System.currentTimeMillis()}"
                ).apply { mkdirs() }

                val sidecars = listOf(
                    dbFile,
                    File("${dbFile.absolutePath}-wal"),
                    File("${dbFile.absolutePath}-shm")
                )
                for (src in sidecars) {
                    if (src.isFile && src.length() > 0L) {
                        src.copyTo(File(snapshotDir, src.name), overwrite = true)
                    }
                }

                // Retain at most the 3 newest pre-upgrade backups to bound storage usage
                backupRoot.listFiles()
                    ?.filter { it.isDirectory && it.name.startsWith("pre_v") }
                    ?.sortedByDescending { it.lastModified() }
                    ?.drop(3)
                    ?.forEach { stale -> runCatching { stale.deleteRecursively() } }
            }.onFailure { err ->
                Log.w(TAG, "Pre-upgrade DB backup skipped: ${err.message}")
            }
        }

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: run {
                    val appContext = context.applicationContext
                    backupDatabaseBeforeUpgradeIfNeeded(appContext)
                    val builder = Room.databaseBuilder(
                        appContext,
                        AppDatabase::class.java,
                        DB_NAME
                    ).addMigrations(
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7,
                        MIGRATION_7_8,
                        MIGRATION_8_9
                    )
                    if (BuildConfig.DEBUG) {
                        builder.fallbackToDestructiveMigration(true)
                    }
                    builder.build().also { INSTANCE = it }
                }
            }
        }
    }
}
