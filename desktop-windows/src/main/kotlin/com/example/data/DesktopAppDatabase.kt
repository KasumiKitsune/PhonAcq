package com.example.data

import android.content.Context
import androidx.room.RoomDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Statement
import java.util.EnumMap
import java.util.EnumSet
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

abstract class AppDatabase : RoomDatabase() {
    abstract fun projectDao(): ProjectDao
    abstract fun wordDao(): WordDao
    abstract fun speakerDao(): SpeakerDao
    abstract fun speakerRecordingDao(): SpeakerRecordingDao
    abstract fun speakerWordNoteDao(): SpeakerWordNoteDao
    abstract suspend fun <R> withTransaction(block: suspend () -> R): R
    open fun close() {}

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val dbFile = File(Context.appDataRootDir, "phonetics_recording_database.db")
                val instance = DesktopSqliteAppDatabase(dbFile)
                INSTANCE = instance
                instance
            }
        }

        internal fun createForTest(dbFile: File): AppDatabase = DesktopSqliteAppDatabase(dbFile)
    }
}

/**
 * Pure JVM / Windows Desktop SQLite implementation of [AppDatabase] backed by `org.xerial:sqlite-jdbc`.
 * Uses identical SQLite table schemas and SQL queries as Android Room, with reactive [MutableStateFlow]
 * invalidation so all UI [Flow] collectors update instantaneously without requiring KSP codegen on Desktop.
 */
private class DesktopSqliteAppDatabase(private val dbFile: File) : AppDatabase() {
    private enum class DbTable {
        PROJECTS,
        WORDS,
        SPEAKERS,
        SPEAKER_RECORDINGS,
        SPEAKER_WORD_NOTES
    }

    private val txMutex = Mutex()
    private val dbLock = Any()
    private val connection: Connection
    private val tableVersions = EnumMap<DbTable, MutableStateFlow<Long>>(DbTable::class.java).apply {
        DbTable.entries.forEach { put(it, MutableStateFlow(0L)) }
    }
    private val txDirtyTables = EnumSet.noneOf(DbTable::class.java)

    private object ActiveTxElement : AbstractCoroutineContextElement(Key) {
        object Key : CoroutineContext.Key<ActiveTxElement>
    }

    private fun ensureColumn(stmt: Statement, table: String, column: String, alterDefinition: String, existingColumns: MutableSet<String>) {
        if (column !in existingColumns) {
            stmt.execute("ALTER TABLE $table ADD COLUMN $column $alterDefinition;")
            existingColumns.add(column)
        }
    }

    private fun readTableColumns(stmt: Statement, table: String): HashSet<String> {
        val columns = HashSet<String>()
        stmt.executeQuery("PRAGMA table_info($table);").use { rs ->
            while (rs.next()) {
                rs.getString("name")?.let { columns.add(it) }
            }
        }
        return columns
    }

    init {
        dbFile.parentFile?.mkdirs()
        Class.forName("org.sqlite.JDBC")
        connection = DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}")
        synchronized(dbLock) {
            connection.createStatement().use { stmt ->
                stmt.execute("PRAGMA journal_mode = WAL;")
                stmt.execute("PRAGMA synchronous = NORMAL;")
                stmt.execute("PRAGMA busy_timeout = 5000;")
                stmt.execute("PRAGMA foreign_keys = ON;")
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS projects (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        name TEXT NOT NULL,
                        createdAt INTEGER NOT NULL,
                        description TEXT NOT NULL DEFAULT '',
                        speakerId INTEGER NOT NULL DEFAULT 1,
                        speakerGroupName TEXT NOT NULL DEFAULT '',
                        enablePicturePrompts INTEGER NOT NULL DEFAULT 0,
                        assignedSpeakerIds TEXT NOT NULL DEFAULT ''
                    );
                    """.trimIndent()
                )
                val projectColumns = readTableColumns(stmt, "projects")
                ensureColumn(stmt, "projects", "description", "TEXT NOT NULL DEFAULT ''", projectColumns)
                ensureColumn(stmt, "projects", "speakerId", "INTEGER NOT NULL DEFAULT 1", projectColumns)
                ensureColumn(stmt, "projects", "speakerGroupName", "TEXT NOT NULL DEFAULT ''", projectColumns)
                ensureColumn(stmt, "projects", "enablePicturePrompts", "INTEGER NOT NULL DEFAULT 0", projectColumns)
                ensureColumn(stmt, "projects", "assignedSpeakerIds", "TEXT NOT NULL DEFAULT ''", projectColumns)
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS words (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        projectId INTEGER NOT NULL,
                        text TEXT NOT NULL,
                        originalIndex INTEGER NOT NULL,
                        isRecorded INTEGER NOT NULL DEFAULT 0,
                        recordingFile TEXT,
                        recordedAt INTEGER,
                        durationMs INTEGER NOT NULL DEFAULT 0,
                        qualityStatus TEXT,
                        avgRms REAL NOT NULL DEFAULT 0,
                        peakAmplitude INTEGER NOT NULL DEFAULT 0,
                        remark TEXT NOT NULL DEFAULT '',
                        groupName TEXT NOT NULL DEFAULT '',
                        speakerNote TEXT NOT NULL DEFAULT '',
                        imagePath TEXT NOT NULL DEFAULT '',
                        FOREIGN KEY(projectId) REFERENCES projects(id) ON DELETE CASCADE
                    );
                    """.trimIndent()
                )
                val wordColumns = readTableColumns(stmt, "words")
                ensureColumn(stmt, "words", "remark", "TEXT NOT NULL DEFAULT ''", wordColumns)
                ensureColumn(stmt, "words", "groupName", "TEXT NOT NULL DEFAULT ''", wordColumns)
                ensureColumn(stmt, "words", "speakerNote", "TEXT NOT NULL DEFAULT ''", wordColumns)
                ensureColumn(stmt, "words", "imagePath", "TEXT NOT NULL DEFAULT ''", wordColumns)
                stmt.execute("CREATE INDEX IF NOT EXISTS index_words_projectId_originalIndex ON words(projectId, originalIndex);")
                stmt.execute("DROP INDEX IF EXISTS index_words_projectId;")
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS speakers (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        name TEXT NOT NULL,
                        gender TEXT NOT NULL,
                        age INTEGER NOT NULL,
                        dialect TEXT NOT NULL,
                        notes TEXT NOT NULL DEFAULT '',
                        groupName TEXT NOT NULL DEFAULT '',
                        createdAt INTEGER NOT NULL
                    );
                    """.trimIndent()
                )
                val speakerColumns = readTableColumns(stmt, "speakers")
                ensureColumn(stmt, "speakers", "notes", "TEXT NOT NULL DEFAULT ''", speakerColumns)
                ensureColumn(stmt, "speakers", "groupName", "TEXT NOT NULL DEFAULT ''", speakerColumns)
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS speaker_recordings (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        wordId INTEGER NOT NULL,
                        speakerId INTEGER NOT NULL,
                        recordingFile TEXT NOT NULL,
                        recordedAt INTEGER NOT NULL,
                        durationMs INTEGER NOT NULL DEFAULT 0,
                        qualityStatus TEXT,
                        avgRms REAL NOT NULL DEFAULT 0,
                        peakAmplitude INTEGER NOT NULL DEFAULT 0,
                        FOREIGN KEY(wordId) REFERENCES words(id) ON DELETE CASCADE,
                        FOREIGN KEY(speakerId) REFERENCES speakers(id) ON DELETE CASCADE
                    );
                    """.trimIndent()
                )
                stmt.execute("DROP INDEX IF EXISTS index_speaker_recordings_wordId;")
                stmt.execute("CREATE INDEX IF NOT EXISTS index_speaker_recordings_speakerId ON speaker_recordings(speakerId);")
                stmt.execute("CREATE UNIQUE INDEX IF NOT EXISTS index_speaker_recordings_wordId_speakerId ON speaker_recordings(wordId, speakerId);")
                stmt.execute(
                    """
                    CREATE TABLE IF NOT EXISTS speaker_word_notes (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        wordId INTEGER NOT NULL,
                        speakerId INTEGER NOT NULL,
                        note TEXT NOT NULL DEFAULT '',
                        updatedAt INTEGER NOT NULL DEFAULT 0,
                        FOREIGN KEY(wordId) REFERENCES words(id) ON DELETE CASCADE,
                        FOREIGN KEY(speakerId) REFERENCES speakers(id) ON DELETE CASCADE
                    );
                    """.trimIndent()
                )
                stmt.execute("DROP INDEX IF EXISTS index_speaker_word_notes_wordId;")
                stmt.execute("CREATE INDEX IF NOT EXISTS index_speaker_word_notes_speakerId ON speaker_word_notes(speakerId);")
                stmt.execute("CREATE UNIQUE INDEX IF NOT EXISTS index_speaker_word_notes_wordId_speakerId ON speaker_word_notes(wordId, speakerId);")
            }
        }
    }

    private fun tableFlow(table: DbTable): MutableStateFlow<Long> = tableVersions.getValue(table)

    private fun notifyChanged(vararg tables: DbTable) {
        for (table in tables) {
            tableFlow(table).update { it + 1L }
        }
    }

    private suspend fun <T> withDbAccess(action: () -> T): T {
        return if (coroutineContext[ActiveTxElement.Key] != null) {
            withContext(Dispatchers.IO) {
                synchronized(dbLock) { action() }
            }
        } else {
            txMutex.withLock {
                withContext(Dispatchers.IO) {
                    synchronized(dbLock) { action() }
                }
            }
        }
    }

    /**
     * Executes [block] inside a JDBC transaction when not already inside an outer transaction
     * (such as [withTransaction]), avoiding partial commits and per-row fsyncs while staying
     * reentrant with `autoCommit = false`.
     */
    private inline fun <T> inTransaction(block: () -> T): T {
        val manageTx = connection.autoCommit
        if (!manageTx) {
            return block()
        }
        connection.autoCommit = false
        var succeeded = false
        return try {
            val result = block()
            connection.commit()
            succeeded = true
            result
        } catch (t: Throwable) {
            if (!succeeded) {
                runCatching { connection.rollback() }
            }
            throw t
        } finally {
            runCatching { connection.autoCommit = true }
        }
    }

    private suspend fun markWriteChanged(vararg tables: DbTable) {
        if (tables.isEmpty()) return
        if (coroutineContext[ActiveTxElement.Key] != null) {
            synchronized(dbLock) {
                tables.forEach { txDirtyTables.add(it) }
            }
        } else {
            notifyChanged(*tables)
        }
    }

    override suspend fun <R> withTransaction(block: suspend () -> R): R {
        if (coroutineContext[ActiveTxElement.Key] != null) {
            return block()
        }
        var committedTables: Array<DbTable> = emptyArray()
        val result = txMutex.withLock {
            withContext(Dispatchers.IO + ActiveTxElement) {
                synchronized(dbLock) {
                    connection.autoCommit = false
                    txDirtyTables.clear()
                }
                try {
                    val res = block()
                    synchronized(dbLock) {
                        connection.commit()
                        connection.autoCommit = true
                        committedTables = txDirtyTables.toTypedArray()
                        txDirtyTables.clear()
                    }
                    res
                } catch (t: Throwable) {
                    synchronized(dbLock) {
                        runCatching { connection.rollback() }
                        runCatching { connection.autoCommit = true }
                        txDirtyTables.clear()
                    }
                    throw t
                }
            }
        }
        if (committedTables.isNotEmpty()) {
            notifyChanged(*committedTables)
        }
        return result
    }

    override fun close() {
        synchronized(dbLock) {
            runCatching {
                if (!connection.isClosed) {
                    connection.close()
                }
            }
        }
    }

    private val projectDaoImpl = object : ProjectDao {
        override fun getAllProjects(): Flow<List<Project>> = tableFlow(DbTable.PROJECTS)
            .map { getAllProjectsSync() }
            .distinctUntilChanged()

        override suspend fun getAllProjectsSync(): List<Project> = withDbAccess {
            val list = ArrayList<Project>()
            connection.prepareStatement("SELECT id, name, createdAt, description, speakerId, speakerGroupName, enablePicturePrompts, assignedSpeakerIds FROM projects ORDER BY createdAt DESC").use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(
                            Project(
                                id = rs.getLong(1),
                                name = rs.getString(2) ?: "",
                                createdAt = rs.getLong(3),
                                description = rs.getString(4) ?: "",
                                speakerId = rs.getLong(5),
                                speakerGroupName = rs.getString(6) ?: "",
                                enablePicturePrompts = rs.getInt(7) != 0,
                                assignedSpeakerIds = rs.getString(8) ?: ""
                            )
                        )
                    }
                }
            }
            list
        }

        override suspend fun getAllProjectIdsSync(): List<Long> = withDbAccess {
            val list = ArrayList<Long>()
            connection.prepareStatement("SELECT id FROM projects").use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(rs.getLong(1))
                    }
                }
            }
            list
        }

        override suspend fun getProjectById(id: Long): Project? = withDbAccess {
            connection.prepareStatement("SELECT id, name, createdAt, description, speakerId, speakerGroupName, enablePicturePrompts, assignedSpeakerIds FROM projects WHERE id = ?").use { ps ->
                ps.setLong(1, id)
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        Project(
                            id = rs.getLong(1),
                            name = rs.getString(2) ?: "",
                            createdAt = rs.getLong(3),
                            description = rs.getString(4) ?: "",
                            speakerId = rs.getLong(5),
                            speakerGroupName = rs.getString(6) ?: "",
                            enablePicturePrompts = rs.getInt(7) != 0,
                            assignedSpeakerIds = rs.getString(8) ?: ""
                        )
                    } else null
                }
            }
        }

        override suspend fun insertProject(project: Project): Long {
            val id = withDbAccess {
                if (project.id > 0L) {
                    connection.prepareStatement(
                        "INSERT OR REPLACE INTO projects (id, name, createdAt, description, speakerId, speakerGroupName, enablePicturePrompts, assignedSpeakerIds) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
                    ).use { ps ->
                        ps.setLong(1, project.id)
                        ps.setString(2, project.name)
                        ps.setLong(3, project.createdAt)
                        ps.setString(4, project.description)
                        ps.setLong(5, project.speakerId)
                        ps.setString(6, project.speakerGroupName)
                        ps.setInt(7, if (project.enablePicturePrompts) 1 else 0)
                        ps.setString(8, project.assignedSpeakerIds)
                        ps.executeUpdate()
                    }
                    project.id
                } else {
                    connection.prepareStatement(
                        "INSERT INTO projects (name, createdAt, description, speakerId, speakerGroupName, enablePicturePrompts, assignedSpeakerIds) VALUES (?, ?, ?, ?, ?, ?, ?)",
                        Statement.RETURN_GENERATED_KEYS
                    ).use { ps ->
                        ps.setString(1, project.name)
                        ps.setLong(2, project.createdAt)
                        ps.setString(3, project.description)
                        ps.setLong(4, project.speakerId)
                        ps.setString(5, project.speakerGroupName)
                        ps.setInt(6, if (project.enablePicturePrompts) 1 else 0)
                        ps.setString(7, project.assignedSpeakerIds)
                        ps.executeUpdate()
                        ps.generatedKeys.use { keys -> if (keys.next()) keys.getLong(1) else 1L }
                    }
                }
            }
            if (project.id > 0L) {
                markWriteChanged(DbTable.PROJECTS, DbTable.WORDS, DbTable.SPEAKER_RECORDINGS, DbTable.SPEAKER_WORD_NOTES)
            } else {
                markWriteChanged(DbTable.PROJECTS)
            }
            return id
        }

        override suspend fun updateProject(project: Project) {
            withDbAccess {
                connection.prepareStatement(
                    "UPDATE projects SET name = ?, createdAt = ?, description = ?, speakerId = ?, speakerGroupName = ?, enablePicturePrompts = ?, assignedSpeakerIds = ? WHERE id = ?"
                ).use { ps ->
                    ps.setString(1, project.name)
                    ps.setLong(2, project.createdAt)
                    ps.setString(3, project.description)
                    ps.setLong(4, project.speakerId)
                    ps.setString(5, project.speakerGroupName)
                    ps.setInt(6, if (project.enablePicturePrompts) 1 else 0)
                    ps.setString(7, project.assignedSpeakerIds)
                    ps.setLong(8, project.id)
                    ps.executeUpdate()
                }
            }
            markWriteChanged(DbTable.PROJECTS)
        }

        override suspend fun deleteProject(project: Project) {
            deleteProjectById(project.id)
        }

        override suspend fun deleteProjectById(id: Long) {
            withDbAccess {
                connection.prepareStatement("DELETE FROM projects WHERE id = ?").use { ps ->
                    ps.setLong(1, id)
                    ps.executeUpdate()
                }
            }
            markWriteChanged(DbTable.PROJECTS, DbTable.WORDS, DbTable.SPEAKER_RECORDINGS, DbTable.SPEAKER_WORD_NOTES)
        }
    }

    private val wordDaoImpl = object : WordDao {
        private fun readWordRow(rs: java.sql.ResultSet): Word {
            val recAtVal = rs.getLong(7)
            val recAt = if (rs.wasNull()) null else recAtVal
            val colCount = rs.metaData.columnCount
            val spkNote = if (colCount >= 14) (rs.getString(14) ?: "") else ""
            val imgPath = if (colCount >= 15) (rs.getString(15) ?: "") else ""
            return Word(
                id = rs.getLong(1),
                projectId = rs.getLong(2),
                text = rs.getString(3) ?: "",
                originalIndex = rs.getInt(4),
                isRecorded = rs.getInt(5) != 0,
                recordingFile = rs.getString(6),
                recordedAt = recAt,
                durationMs = rs.getLong(8),
                qualityStatus = rs.getString(9),
                avgRms = rs.getFloat(10),
                peakAmplitude = rs.getInt(11),
                remark = rs.getString(12) ?: "",
                groupName = rs.getString(13) ?: "",
                speakerNote = spkNote,
                imagePath = imgPath
            )
        }

        override fun getWordsForProject(projectId: Long): Flow<List<Word>> = tableFlow(DbTable.WORDS)
            .map { getWordsForProjectSync(projectId) }
            .distinctUntilChanged()

        override fun getWordsForProjectWithSpeaker(projectId: Long, speakerId: Long): Flow<List<Word>> = combine(
            tableFlow(DbTable.WORDS),
            tableFlow(DbTable.SPEAKER_RECORDINGS),
            tableFlow(DbTable.SPEAKER_WORD_NOTES)
        ) { _, _, _ -> }
            .map { getWordsForProjectWithSpeakerSync(projectId, speakerId) }
            .distinctUntilChanged()

        override suspend fun getWordsForProjectWithSpeakerSync(projectId: Long, speakerId: Long): List<Word> = withDbAccess {
            val list = ArrayList<Word>()
            connection.prepareStatement(
                """
                SELECT w.id, w.projectId, w.text, w.originalIndex,
                       (CASE WHEN r.id IS NOT NULL THEN 1 ELSE 0 END) as isRecorded,
                       r.recordingFile as recordingFile,
                       r.recordedAt as recordedAt,
                       COALESCE(r.durationMs, 0) as durationMs,
                       r.qualityStatus as qualityStatus,
                       COALESCE(r.avgRms, 0) as avgRms,
                       COALESCE(r.peakAmplitude, 0) as peakAmplitude,
                       w.remark as remark,
                       w.groupName as groupName,
                       COALESCE(n.note, '') as speakerNote,
                       w.imagePath as imagePath
                FROM words w
                LEFT JOIN speaker_recordings r ON w.id = r.wordId AND r.speakerId = ?
                LEFT JOIN speaker_word_notes n ON w.id = n.wordId AND n.speakerId = ?
                WHERE w.projectId = ?
                ORDER BY w.originalIndex ASC
                """.trimIndent()
            ).use { ps ->
                ps.setLong(1, speakerId)
                ps.setLong(2, speakerId)
                ps.setLong(3, projectId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(readWordRow(rs))
                    }
                }
            }
            list
        }

        override suspend fun getWordsForProjectSync(projectId: Long): List<Word> = withDbAccess {
            val list = ArrayList<Word>()
            connection.prepareStatement(
                """
                SELECT id, projectId, text, originalIndex, isRecorded, recordingFile,
                       recordedAt, durationMs, qualityStatus, avgRms, peakAmplitude, remark, groupName, speakerNote, imagePath
                FROM words WHERE projectId = ? ORDER BY originalIndex ASC
                """.trimIndent()
            ).use { ps ->
                ps.setLong(1, projectId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(readWordRow(rs))
                    }
                }
            }
            list
        }

        override suspend fun getWordById(id: Long): Word? = withDbAccess {
            connection.prepareStatement(
                """
                SELECT id, projectId, text, originalIndex, isRecorded, recordingFile,
                       recordedAt, durationMs, qualityStatus, avgRms, peakAmplitude, remark, groupName, speakerNote, imagePath
                FROM words WHERE id = ?
                """.trimIndent()
            ).use { ps ->
                ps.setLong(1, id)
                ps.executeQuery().use { rs -> if (rs.next()) readWordRow(rs) else null }
            }
        }

        override suspend fun getWordByIdWithSpeaker(id: Long, speakerId: Long): Word? = withDbAccess {
            connection.prepareStatement(
                """
                SELECT w.id, w.projectId, w.text, w.originalIndex,
                       (CASE WHEN r.id IS NOT NULL THEN 1 ELSE 0 END) as isRecorded,
                       r.recordingFile as recordingFile,
                       r.recordedAt as recordedAt,
                       COALESCE(r.durationMs, 0) as durationMs,
                       r.qualityStatus as qualityStatus,
                       COALESCE(r.avgRms, 0) as avgRms,
                       COALESCE(r.peakAmplitude, 0) as peakAmplitude,
                       w.remark as remark,
                       w.groupName as groupName,
                       COALESCE(n.note, '') as speakerNote,
                       w.imagePath as imagePath
                FROM words w
                LEFT JOIN speaker_recordings r ON w.id = r.wordId AND r.speakerId = ?
                LEFT JOIN speaker_word_notes n ON w.id = n.wordId AND n.speakerId = ?
                WHERE w.id = ?
                """.trimIndent()
            ).use { ps ->
                ps.setLong(1, speakerId)
                ps.setLong(2, speakerId)
                ps.setLong(3, id)
                ps.executeQuery().use { rs -> if (rs.next()) readWordRow(rs) else null }
            }
        }

        private fun bindWordDataColumns(ps: PreparedStatement, startIdx: Int, word: Word) {
            ps.setLong(startIdx, word.projectId)
            ps.setString(startIdx + 1, word.text)
            ps.setInt(startIdx + 2, word.originalIndex)
            ps.setInt(startIdx + 3, if (word.isRecorded) 1 else 0)
            ps.setString(startIdx + 4, word.recordingFile)
            if (word.recordedAt != null) ps.setLong(startIdx + 5, word.recordedAt) else ps.setNull(startIdx + 5, java.sql.Types.INTEGER)
            ps.setLong(startIdx + 6, word.durationMs)
            ps.setString(startIdx + 7, word.qualityStatus)
            ps.setFloat(startIdx + 8, word.avgRms)
            ps.setInt(startIdx + 9, word.peakAmplitude)
            ps.setString(startIdx + 10, word.remark)
            ps.setString(startIdx + 11, word.groupName)
            ps.setString(startIdx + 12, word.speakerNote)
            ps.setString(startIdx + 13, word.imagePath)
        }

        override suspend fun insertWords(words: List<Word>) {
            if (words.isEmpty()) return
            val withoutId = words.filter { it.id <= 0L }
            val withId = words.filter { it.id > 0L }
            withDbAccess {
                inTransaction {
                    if (withoutId.isNotEmpty()) {
                        connection.prepareStatement(
                            """
                            INSERT INTO words (projectId, text, originalIndex, isRecorded, recordingFile, recordedAt, durationMs, qualityStatus, avgRms, peakAmplitude, remark, groupName, speakerNote, imagePath)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """.trimIndent()
                        ).use { ps ->
                            for (w in withoutId) {
                                bindWordDataColumns(ps, 1, w)
                                ps.addBatch()
                            }
                            ps.executeBatch()
                        }
                    }
                    if (withId.isNotEmpty()) {
                        connection.prepareStatement(
                            """
                            INSERT OR REPLACE INTO words (id, projectId, text, originalIndex, isRecorded, recordingFile, recordedAt, durationMs, qualityStatus, avgRms, peakAmplitude, remark, groupName, speakerNote, imagePath)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """.trimIndent()
                        ).use { ps ->
                            for (w in withId) {
                                ps.setLong(1, w.id)
                                bindWordDataColumns(ps, 2, w)
                                ps.addBatch()
                            }
                            ps.executeBatch()
                        }
                    }
                }
            }
            if (withId.isNotEmpty()) {
                markWriteChanged(DbTable.WORDS, DbTable.SPEAKER_RECORDINGS, DbTable.SPEAKER_WORD_NOTES)
            } else {
                markWriteChanged(DbTable.WORDS)
            }
        }

        override suspend fun insertWord(word: Word): Long {
            val id = withDbAccess {
                if (word.id > 0L) {
                    connection.prepareStatement(
                        """
                        INSERT OR REPLACE INTO words (id, projectId, text, originalIndex, isRecorded, recordingFile, recordedAt, durationMs, qualityStatus, avgRms, peakAmplitude, remark, groupName, speakerNote, imagePath)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent()
                    ).use { ps ->
                        ps.setLong(1, word.id)
                        bindWordDataColumns(ps, 2, word)
                        ps.executeUpdate()
                    }
                    word.id
                } else {
                    connection.prepareStatement(
                        """
                        INSERT INTO words (projectId, text, originalIndex, isRecorded, recordingFile, recordedAt, durationMs, qualityStatus, avgRms, peakAmplitude, remark, groupName, speakerNote, imagePath)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                        Statement.RETURN_GENERATED_KEYS
                    ).use { ps ->
                        bindWordDataColumns(ps, 1, word)
                        ps.executeUpdate()
                        ps.generatedKeys.use { keys -> if (keys.next()) keys.getLong(1) else 1L }
                    }
                }
            }
            if (word.id > 0L) {
                markWriteChanged(DbTable.WORDS, DbTable.SPEAKER_RECORDINGS, DbTable.SPEAKER_WORD_NOTES)
            } else {
                markWriteChanged(DbTable.WORDS)
            }
            return id
        }

        override suspend fun updateWord(word: Word) {
            withDbAccess {
                connection.prepareStatement(
                    """
                    UPDATE words SET projectId = ?, text = ?, originalIndex = ?, isRecorded = ?, recordingFile = ?,
                    recordedAt = ?, durationMs = ?, qualityStatus = ?, avgRms = ?, peakAmplitude = ?, remark = ?, groupName = ?, speakerNote = ?, imagePath = ?
                    WHERE id = ?
                    """.trimIndent()
                ).use { ps ->
                    bindWordDataColumns(ps, 1, word)
                    ps.setLong(15, word.id)
                    ps.executeUpdate()
                }
            }
            markWriteChanged(DbTable.WORDS)
        }

        override suspend fun updateWords(words: List<Word>) {
            if (words.isEmpty()) return
            withDbAccess {
                inTransaction {
                    connection.prepareStatement(
                        """
                        UPDATE words SET projectId = ?, text = ?, originalIndex = ?, isRecorded = ?, recordingFile = ?,
                        recordedAt = ?, durationMs = ?, qualityStatus = ?, avgRms = ?, peakAmplitude = ?, remark = ?, groupName = ?, speakerNote = ?, imagePath = ?
                        WHERE id = ?
                        """.trimIndent()
                    ).use { ps ->
                        for (word in words) {
                            bindWordDataColumns(ps, 1, word)
                            ps.setLong(15, word.id)
                            ps.addBatch()
                        }
                        ps.executeBatch()
                    }
                }
            }
            markWriteChanged(DbTable.WORDS)
        }

        override suspend fun deleteWordById(wordId: Long) {
            withDbAccess {
                connection.prepareStatement("DELETE FROM words WHERE id = ?").use { ps ->
                    ps.setLong(1, wordId)
                    ps.executeUpdate()
                }
            }
            markWriteChanged(DbTable.WORDS, DbTable.SPEAKER_RECORDINGS, DbTable.SPEAKER_WORD_NOTES)
        }

        override suspend fun deleteWordsByIds(wordIds: List<Long>) {
            if (wordIds.isEmpty()) return
            withDbAccess {
                inTransaction {
                    connection.prepareStatement("DELETE FROM words WHERE id = ?").use { ps ->
                        for (id in wordIds) {
                            ps.setLong(1, id)
                            ps.addBatch()
                        }
                        ps.executeBatch()
                    }
                }
            }
            markWriteChanged(DbTable.WORDS, DbTable.SPEAKER_RECORDINGS, DbTable.SPEAKER_WORD_NOTES)
        }

        override suspend fun getMaxOriginalIndex(projectId: Long): Int = withDbAccess {
            connection.prepareStatement("SELECT COALESCE(MAX(originalIndex), -1) FROM words WHERE projectId = ?").use { ps ->
                ps.setLong(1, projectId)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else -1 }
            }
        }

        override suspend fun shiftOriginalIndicesAfter(projectId: Long, afterIndex: Int) {
            withDbAccess {
                connection.prepareStatement(
                    "UPDATE words SET originalIndex = originalIndex + 1 WHERE projectId = ? AND originalIndex > ?"
                ).use { ps ->
                    ps.setLong(1, projectId)
                    ps.setInt(2, afterIndex)
                    ps.executeUpdate()
                }
            }
            markWriteChanged(DbTable.WORDS)
        }

        override suspend fun deleteWordsForProject(projectId: Long) {
            withDbAccess {
                connection.prepareStatement("DELETE FROM words WHERE projectId = ?").use { ps ->
                    ps.setLong(1, projectId)
                    ps.executeUpdate()
                }
            }
            markWriteChanged(DbTable.WORDS, DbTable.SPEAKER_RECORDINGS, DbTable.SPEAKER_WORD_NOTES)
        }

        override suspend fun resetProjectRecordings(projectId: Long) {
            withDbAccess {
                connection.prepareStatement(
                    "DELETE FROM speaker_recordings WHERE wordId IN (SELECT id FROM words WHERE projectId = ?)"
                ).use { ps ->
                    ps.setLong(1, projectId)
                    ps.executeUpdate()
                }
            }
            markWriteChanged(DbTable.SPEAKER_RECORDINGS)
        }

        override fun getWordCountFlow(projectId: Long): Flow<Int> = tableFlow(DbTable.WORDS)
            .map { getWordCount(projectId) }
            .distinctUntilChanged()

        override fun getRecordedCountFlow(projectId: Long, speakerId: Long): Flow<Int> = combine(
            tableFlow(DbTable.SPEAKER_RECORDINGS),
            tableFlow(DbTable.WORDS)
        ) { _, _ -> }
            .map { getRecordedCount(projectId, speakerId) }
            .distinctUntilChanged()

        override suspend fun getWordCount(projectId: Long): Int = withDbAccess {
            connection.prepareStatement("SELECT COUNT(*) FROM words WHERE projectId = ?").use { ps ->
                ps.setLong(1, projectId)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
        }

        override suspend fun getRecordedCount(projectId: Long, speakerId: Long): Int = withDbAccess {
            connection.prepareStatement(
                "SELECT COUNT(*) FROM speaker_recordings r JOIN words w ON r.wordId = w.id WHERE w.projectId = ? AND r.speakerId = ?"
            ).use { ps ->
                ps.setLong(1, projectId)
                ps.setLong(2, speakerId)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
        }

        override suspend fun getTotalRecordingsInProject(projectId: Long): Int = withDbAccess {
            connection.prepareStatement(
                "SELECT COUNT(*) FROM speaker_recordings r JOIN words w ON r.wordId = w.id WHERE w.projectId = ?"
            ).use { ps ->
                ps.setLong(1, projectId)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
        }

        override suspend fun getAllProjectWordCounts(): List<ProjectWordCountTuple> = withDbAccess {
            val list = ArrayList<ProjectWordCountTuple>()
            connection.prepareStatement("SELECT projectId, COUNT(*) as wordCount FROM words GROUP BY projectId").use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(ProjectWordCountTuple(projectId = rs.getLong(1), wordCount = rs.getInt(2)))
                    }
                }
            }
            list
        }

        override suspend fun getAllProjectImagePaths(): List<ProjectImagePathTuple> = withDbAccess {
            val list = ArrayList<ProjectImagePathTuple>()
            connection.prepareStatement(
                "SELECT DISTINCT projectId, imagePath FROM words WHERE imagePath IS NOT NULL AND imagePath != ''"
            ).use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(
                            ProjectImagePathTuple(
                                projectId = rs.getLong(1),
                                imagePath = rs.getString(2) ?: ""
                            )
                        )
                    }
                }
            }
            list
        }

        override suspend fun getAllProjectSpeakerRecordingCounts(): List<ProjectSpeakerRecordingCountTuple> = withDbAccess {
            val list = ArrayList<ProjectSpeakerRecordingCountTuple>()
            connection.prepareStatement(
                "SELECT w.projectId as projectId, r.speakerId as speakerId, COUNT(*) as recordedCount FROM speaker_recordings r JOIN words w ON r.wordId = w.id GROUP BY w.projectId, r.speakerId"
            ).use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(
                            ProjectSpeakerRecordingCountTuple(
                                projectId = rs.getLong(1),
                                speakerId = rs.getLong(2),
                                recordedCount = rs.getInt(3)
                            )
                        )
                    }
                }
            }
            list
        }

        override suspend fun getSpeakerRecordingCountsForProject(projectId: Long): List<SpeakerRecordingCountTuple> = withDbAccess {
            val list = ArrayList<SpeakerRecordingCountTuple>()
            connection.prepareStatement(
                """
                SELECT r.speakerId as speakerId, COUNT(*) as recordedCount
                FROM speaker_recordings r
                JOIN words w ON r.wordId = w.id
                WHERE w.projectId = ?
                  AND r.recordingFile IS NOT NULL
                  AND r.recordingFile != ''
                GROUP BY r.speakerId
                """.trimIndent()
            ).use { ps ->
                ps.setLong(1, projectId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(
                            SpeakerRecordingCountTuple(
                                speakerId = rs.getLong(1),
                                recordedCount = rs.getInt(2)
                            )
                        )
                    }
                }
            }
            list
        }

        override suspend fun getRecordedSpeakerCountsByWord(projectId: Long): List<WordSpeakerCountTuple> = withDbAccess {
            val list = ArrayList<WordSpeakerCountTuple>()
            connection.prepareStatement(
                """
                SELECT r.wordId as wordId, COUNT(DISTINCT r.speakerId) as speakerCount
                FROM speaker_recordings r
                JOIN words w ON r.wordId = w.id
                WHERE w.projectId = ?
                  AND r.recordingFile IS NOT NULL
                  AND r.recordingFile != ''
                GROUP BY r.wordId
                """.trimIndent()
            ).use { ps ->
                ps.setLong(1, projectId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(
                            WordSpeakerCountTuple(
                                wordId = rs.getLong(1),
                                speakerCount = rs.getInt(2)
                            )
                        )
                    }
                }
            }
            list
        }
    }

    private val speakerDaoImpl = object : SpeakerDao {
        private fun readSpeaker(rs: java.sql.ResultSet): Speaker = Speaker(
            id = rs.getLong(1),
            name = rs.getString(2) ?: "",
            gender = rs.getString(3) ?: "",
            age = rs.getInt(4),
            dialect = rs.getString(5) ?: "",
            notes = rs.getString(6) ?: "",
            groupName = rs.getString(7) ?: "",
            createdAt = rs.getLong(8)
        )

        override fun getAllSpeakers(): Flow<List<Speaker>> = tableFlow(DbTable.SPEAKERS)
            .map { getAllSpeakersSync() }
            .distinctUntilChanged()

        override suspend fun getAllSpeakersSync(): List<Speaker> = withDbAccess {
            val list = ArrayList<Speaker>()
            connection.prepareStatement(
                "SELECT id, name, gender, age, dialect, notes, groupName, createdAt FROM speakers ORDER BY groupName ASC, name ASC"
            ).use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) list.add(readSpeaker(rs))
                }
            }
            list
        }

        override suspend fun getSpeakerById(id: Long): Speaker? = withDbAccess {
            connection.prepareStatement(
                "SELECT id, name, gender, age, dialect, notes, groupName, createdAt FROM speakers WHERE id = ?"
            ).use { ps ->
                ps.setLong(1, id)
                ps.executeQuery().use { rs -> if (rs.next()) readSpeaker(rs) else null }
            }
        }

        override suspend fun insertSpeaker(speaker: Speaker): Long {
            val id = withDbAccess {
                if (speaker.id > 0L) {
                    connection.prepareStatement(
                        "INSERT OR REPLACE INTO speakers (id, name, gender, age, dialect, notes, groupName, createdAt) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
                    ).use { ps ->
                        ps.setLong(1, speaker.id)
                        ps.setString(2, speaker.name)
                        ps.setString(3, speaker.gender)
                        ps.setInt(4, speaker.age)
                        ps.setString(5, speaker.dialect)
                        ps.setString(6, speaker.notes)
                        ps.setString(7, speaker.groupName)
                        ps.setLong(8, speaker.createdAt)
                        ps.executeUpdate()
                    }
                    speaker.id
                } else {
                    connection.prepareStatement(
                        "INSERT INTO speakers (name, gender, age, dialect, notes, groupName, createdAt) VALUES (?, ?, ?, ?, ?, ?, ?)",
                        Statement.RETURN_GENERATED_KEYS
                    ).use { ps ->
                        ps.setString(1, speaker.name)
                        ps.setString(2, speaker.gender)
                        ps.setInt(3, speaker.age)
                        ps.setString(4, speaker.dialect)
                        ps.setString(5, speaker.notes)
                        ps.setString(6, speaker.groupName)
                        ps.setLong(7, speaker.createdAt)
                        ps.executeUpdate()
                        ps.generatedKeys.use { keys -> if (keys.next()) keys.getLong(1) else 1L }
                    }
                }
            }
            if (speaker.id > 0L) {
                markWriteChanged(DbTable.SPEAKERS, DbTable.SPEAKER_RECORDINGS, DbTable.SPEAKER_WORD_NOTES)
            } else {
                markWriteChanged(DbTable.SPEAKERS)
            }
            return id
        }

        override suspend fun updateSpeaker(speaker: Speaker) {
            withDbAccess {
                connection.prepareStatement(
                    "UPDATE speakers SET name = ?, gender = ?, age = ?, dialect = ?, notes = ?, groupName = ?, createdAt = ? WHERE id = ?"
                ).use { ps ->
                    ps.setString(1, speaker.name)
                    ps.setString(2, speaker.gender)
                    ps.setInt(3, speaker.age)
                    ps.setString(4, speaker.dialect)
                    ps.setString(5, speaker.notes)
                    ps.setString(6, speaker.groupName)
                    ps.setLong(7, speaker.createdAt)
                    ps.setLong(8, speaker.id)
                    ps.executeUpdate()
                }
            }
            markWriteChanged(DbTable.SPEAKERS)
        }

        override suspend fun deleteSpeaker(speaker: Speaker) {
            deleteSpeakerById(speaker.id)
        }

        override suspend fun deleteSpeakerById(id: Long) {
            withDbAccess {
                connection.prepareStatement("DELETE FROM speakers WHERE id = ?").use { ps ->
                    ps.setLong(1, id)
                    ps.executeUpdate()
                }
            }
            markWriteChanged(DbTable.SPEAKERS, DbTable.SPEAKER_RECORDINGS, DbTable.SPEAKER_WORD_NOTES)
        }
    }

    private val speakerRecordingDaoImpl = object : SpeakerRecordingDao {
        private fun readRec(rs: java.sql.ResultSet): SpeakerRecording = SpeakerRecording(
            id = rs.getLong(1),
            wordId = rs.getLong(2),
            speakerId = rs.getLong(3),
            recordingFile = rs.getString(4) ?: "",
            recordedAt = rs.getLong(5),
            durationMs = rs.getLong(6),
            qualityStatus = rs.getString(7),
            avgRms = rs.getFloat(8),
            peakAmplitude = rs.getInt(9)
        )

        override suspend fun getRecording(wordId: Long, speakerId: Long): SpeakerRecording? = withDbAccess {
            connection.prepareStatement(
                "SELECT id, wordId, speakerId, recordingFile, recordedAt, durationMs, qualityStatus, avgRms, peakAmplitude FROM speaker_recordings WHERE wordId = ? AND speakerId = ?"
            ).use { ps ->
                ps.setLong(1, wordId)
                ps.setLong(2, speakerId)
                ps.executeQuery().use { rs -> if (rs.next()) readRec(rs) else null }
            }
        }

        override suspend fun getRecordingsForWord(wordId: Long): List<SpeakerRecording> = withDbAccess {
            val list = ArrayList<SpeakerRecording>()
            connection.prepareStatement(
                "SELECT id, wordId, speakerId, recordingFile, recordedAt, durationMs, qualityStatus, avgRms, peakAmplitude FROM speaker_recordings WHERE wordId = ?"
            ).use { ps ->
                ps.setLong(1, wordId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) list.add(readRec(rs))
                }
            }
            list
        }

        override suspend fun getRecordingsForProject(projectId: Long): List<SpeakerRecording> = withDbAccess {
            val list = ArrayList<SpeakerRecording>()
            connection.prepareStatement(
                """
                SELECT r.id, r.wordId, r.speakerId, r.recordingFile, r.recordedAt,
                       r.durationMs, r.qualityStatus, r.avgRms, r.peakAmplitude
                FROM speaker_recordings r
                JOIN words w ON r.wordId = w.id
                WHERE w.projectId = ?
                """.trimIndent()
            ).use { ps ->
                ps.setLong(1, projectId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) list.add(readRec(rs))
                }
            }
            list
        }

        override suspend fun insertRecording(recording: SpeakerRecording): Long {
            val id = withDbAccess {
                if (recording.id > 0L) {
                    connection.prepareStatement(
                        """
                        INSERT OR REPLACE INTO speaker_recordings (id, wordId, speakerId, recordingFile, recordedAt, durationMs, qualityStatus, avgRms, peakAmplitude)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent()
                    ).use { ps ->
                        ps.setLong(1, recording.id)
                        ps.setLong(2, recording.wordId)
                        ps.setLong(3, recording.speakerId)
                        ps.setString(4, recording.recordingFile)
                        ps.setLong(5, recording.recordedAt)
                        ps.setLong(6, recording.durationMs)
                        ps.setString(7, recording.qualityStatus)
                        ps.setFloat(8, recording.avgRms)
                        ps.setInt(9, recording.peakAmplitude)
                        ps.executeUpdate()
                    }
                    recording.id
                } else {
                    connection.prepareStatement(
                        """
                        INSERT OR REPLACE INTO speaker_recordings (wordId, speakerId, recordingFile, recordedAt, durationMs, qualityStatus, avgRms, peakAmplitude)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                        Statement.RETURN_GENERATED_KEYS
                    ).use { ps ->
                        ps.setLong(1, recording.wordId)
                        ps.setLong(2, recording.speakerId)
                        ps.setString(3, recording.recordingFile)
                        ps.setLong(4, recording.recordedAt)
                        ps.setLong(5, recording.durationMs)
                        ps.setString(6, recording.qualityStatus)
                        ps.setFloat(7, recording.avgRms)
                        ps.setInt(8, recording.peakAmplitude)
                        ps.executeUpdate()
                        ps.generatedKeys.use { keys -> if (keys.next()) keys.getLong(1) else 1L }
                    }
                }
            }
            markWriteChanged(DbTable.SPEAKER_RECORDINGS)
            return id
        }

        override suspend fun insertRecordings(recordings: List<SpeakerRecording>) {
            if (recordings.isEmpty()) return
            val withoutId = recordings.filter { it.id <= 0L }
            val withId = recordings.filter { it.id > 0L }
            withDbAccess {
                inTransaction {
                    if (withoutId.isNotEmpty()) {
                        connection.prepareStatement(
                            """
                            INSERT OR REPLACE INTO speaker_recordings (wordId, speakerId, recordingFile, recordedAt, durationMs, qualityStatus, avgRms, peakAmplitude)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                            """.trimIndent()
                        ).use { ps ->
                            for (recording in withoutId) {
                                ps.setLong(1, recording.wordId)
                                ps.setLong(2, recording.speakerId)
                                ps.setString(3, recording.recordingFile)
                                ps.setLong(4, recording.recordedAt)
                                ps.setLong(5, recording.durationMs)
                                ps.setString(6, recording.qualityStatus)
                                ps.setFloat(7, recording.avgRms)
                                ps.setInt(8, recording.peakAmplitude)
                                ps.addBatch()
                            }
                            ps.executeBatch()
                        }
                    }
                    if (withId.isNotEmpty()) {
                        connection.prepareStatement(
                            """
                            INSERT OR REPLACE INTO speaker_recordings (id, wordId, speakerId, recordingFile, recordedAt, durationMs, qualityStatus, avgRms, peakAmplitude)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """.trimIndent()
                        ).use { ps ->
                            for (recording in withId) {
                                ps.setLong(1, recording.id)
                                ps.setLong(2, recording.wordId)
                                ps.setLong(3, recording.speakerId)
                                ps.setString(4, recording.recordingFile)
                                ps.setLong(5, recording.recordedAt)
                                ps.setLong(6, recording.durationMs)
                                ps.setString(7, recording.qualityStatus)
                                ps.setFloat(8, recording.avgRms)
                                ps.setInt(9, recording.peakAmplitude)
                                ps.addBatch()
                            }
                            ps.executeBatch()
                        }
                    }
                }
            }
            markWriteChanged(DbTable.SPEAKER_RECORDINGS)
        }

        override suspend fun deleteRecording(wordId: Long, speakerId: Long) {
            withDbAccess {
                connection.prepareStatement("DELETE FROM speaker_recordings WHERE wordId = ? AND speakerId = ?").use { ps ->
                    ps.setLong(1, wordId)
                    ps.setLong(2, speakerId)
                    ps.executeUpdate()
                }
            }
            markWriteChanged(DbTable.SPEAKER_RECORDINGS)
        }

        override suspend fun deleteRecordingsForSpeaker(speakerId: Long) {
            withDbAccess {
                connection.prepareStatement("DELETE FROM speaker_recordings WHERE speakerId = ?").use { ps ->
                    ps.setLong(1, speakerId)
                    ps.executeUpdate()
                }
            }
            markWriteChanged(DbTable.SPEAKER_RECORDINGS)
        }

        override suspend fun deleteRecordingsForSpeakerInProject(projectId: Long, speakerId: Long) {
            withDbAccess {
                connection.prepareStatement(
                    "DELETE FROM speaker_recordings WHERE speakerId = ? AND wordId IN (SELECT id FROM words WHERE projectId = ?)"
                ).use { ps ->
                    ps.setLong(1, speakerId)
                    ps.setLong(2, projectId)
                    ps.executeUpdate()
                }
            }
            markWriteChanged(DbTable.SPEAKER_RECORDINGS)
        }

        override suspend fun getRecordedSpeakerIdsForProject(projectId: Long): List<Long> = withDbAccess {
            val list = ArrayList<Long>()
            connection.prepareStatement(
                "SELECT DISTINCT r.speakerId FROM speaker_recordings r JOIN words w ON r.wordId = w.id WHERE w.projectId = ?"
            ).use { ps ->
                ps.setLong(1, projectId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(rs.getLong(1))
                    }
                }
            }
            list
        }

        override suspend fun getRecordingFilesForSpeakerInProject(projectId: Long, speakerId: Long): List<String> = withDbAccess {
            val list = ArrayList<String>()
            connection.prepareStatement(
                "SELECT r.recordingFile FROM speaker_recordings r JOIN words w ON r.wordId = w.id WHERE w.projectId = ? AND r.speakerId = ?"
            ).use { ps ->
                ps.setLong(1, projectId)
                ps.setLong(2, speakerId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        rs.getString(1)?.let { if (it.isNotBlank()) list.add(it) }
                    }
                }
            }
            list
        }

        override suspend fun getRecordingEntriesForSpeaker(speakerId: Long): List<ProjectRecordingEntryTuple> = withDbAccess {
            val list = ArrayList<ProjectRecordingEntryTuple>()
            connection.prepareStatement(
                """
                SELECT w.projectId as projectId,
                       r.wordId as wordId,
                       r.speakerId as speakerId,
                       r.recordingFile as recordingFile,
                       r.durationMs as durationMs,
                       r.qualityStatus as qualityStatus
                FROM speaker_recordings r
                JOIN words w ON r.wordId = w.id
                WHERE r.speakerId = ?
                """.trimIndent()
            ).use { ps ->
                ps.setLong(1, speakerId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(
                            ProjectRecordingEntryTuple(
                                projectId = rs.getLong(1),
                                wordId = rs.getLong(2),
                                speakerId = rs.getLong(3),
                                recordingFile = rs.getString(4) ?: "",
                                durationMs = rs.getLong(5),
                                qualityStatus = rs.getString(6)
                            )
                        )
                    }
                }
            }
            list
        }

        override suspend fun getAllProjectRecordingEntries(): List<ProjectRecordingEntryTuple> = withDbAccess {
            val list = ArrayList<ProjectRecordingEntryTuple>()
            connection.prepareStatement(
                """
                SELECT w.projectId as projectId,
                       r.wordId as wordId,
                       r.speakerId as speakerId,
                       r.recordingFile as recordingFile,
                       r.durationMs as durationMs,
                       r.qualityStatus as qualityStatus
                FROM speaker_recordings r
                JOIN words w ON r.wordId = w.id
                """.trimIndent()
            ).use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        list.add(
                            ProjectRecordingEntryTuple(
                                projectId = rs.getLong(1),
                                wordId = rs.getLong(2),
                                speakerId = rs.getLong(3),
                                recordingFile = rs.getString(4) ?: "",
                                durationMs = rs.getLong(5),
                                qualityStatus = rs.getString(6)
                            )
                        )
                    }
                }
            }
            list
        }
    }

    private val speakerWordNoteDaoImpl = object : SpeakerWordNoteDao {
        private fun readNote(rs: java.sql.ResultSet): SpeakerWordNote = SpeakerWordNote(
            id = rs.getLong(1),
            wordId = rs.getLong(2),
            speakerId = rs.getLong(3),
            note = rs.getString(4) ?: "",
            updatedAt = rs.getLong(5)
        )

        override suspend fun getNote(wordId: Long, speakerId: Long): SpeakerWordNote? = withDbAccess {
            connection.prepareStatement(
                "SELECT id, wordId, speakerId, note, updatedAt FROM speaker_word_notes WHERE wordId = ? AND speakerId = ?"
            ).use { ps ->
                ps.setLong(1, wordId)
                ps.setLong(2, speakerId)
                ps.executeQuery().use { rs -> if (rs.next()) readNote(rs) else null }
            }
        }

        override suspend fun getNotesForWord(wordId: Long): List<SpeakerWordNote> = withDbAccess {
            val list = ArrayList<SpeakerWordNote>()
            connection.prepareStatement(
                "SELECT id, wordId, speakerId, note, updatedAt FROM speaker_word_notes WHERE wordId = ?"
            ).use { ps ->
                ps.setLong(1, wordId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) list.add(readNote(rs))
                }
            }
            list
        }

        override suspend fun getNotesForProject(projectId: Long): List<SpeakerWordNote> = withDbAccess {
            val list = ArrayList<SpeakerWordNote>()
            connection.prepareStatement(
                """
                SELECT n.id, n.wordId, n.speakerId, n.note, n.updatedAt
                FROM speaker_word_notes n
                JOIN words w ON n.wordId = w.id
                WHERE w.projectId = ?
                """.trimIndent()
            ).use { ps ->
                ps.setLong(1, projectId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) list.add(readNote(rs))
                }
            }
            list
        }

        override suspend fun upsertNote(note: SpeakerWordNote): Long {
            val id = withDbAccess {
                if (note.id > 0L) {
                    connection.prepareStatement(
                        """
                        INSERT OR REPLACE INTO speaker_word_notes (id, wordId, speakerId, note, updatedAt)
                        VALUES (?, ?, ?, ?, ?)
                        """.trimIndent()
                    ).use { ps ->
                        ps.setLong(1, note.id)
                        ps.setLong(2, note.wordId)
                        ps.setLong(3, note.speakerId)
                        ps.setString(4, note.note)
                        ps.setLong(5, note.updatedAt)
                        ps.executeUpdate()
                    }
                    note.id
                } else {
                    connection.prepareStatement(
                        """
                        INSERT OR REPLACE INTO speaker_word_notes (wordId, speakerId, note, updatedAt)
                        VALUES (?, ?, ?, ?)
                        """.trimIndent(),
                        Statement.RETURN_GENERATED_KEYS
                    ).use { ps ->
                        ps.setLong(1, note.wordId)
                        ps.setLong(2, note.speakerId)
                        ps.setString(3, note.note)
                        ps.setLong(4, note.updatedAt)
                        ps.executeUpdate()
                        ps.generatedKeys.use { keys -> if (keys.next()) keys.getLong(1) else 1L }
                    }
                }
            }
            markWriteChanged(DbTable.SPEAKER_WORD_NOTES)
            return id
        }

        override suspend fun upsertNotes(notes: List<SpeakerWordNote>) {
            if (notes.isEmpty()) return
            val withoutId = notes.filter { it.id <= 0L }
            val withId = notes.filter { it.id > 0L }
            withDbAccess {
                inTransaction {
                    if (withoutId.isNotEmpty()) {
                        connection.prepareStatement(
                            """
                            INSERT OR REPLACE INTO speaker_word_notes (wordId, speakerId, note, updatedAt)
                            VALUES (?, ?, ?, ?)
                            """.trimIndent()
                        ).use { ps ->
                            for (note in withoutId) {
                                ps.setLong(1, note.wordId)
                                ps.setLong(2, note.speakerId)
                                ps.setString(3, note.note)
                                ps.setLong(4, note.updatedAt)
                                ps.addBatch()
                            }
                            ps.executeBatch()
                        }
                    }
                    if (withId.isNotEmpty()) {
                        connection.prepareStatement(
                            """
                            INSERT OR REPLACE INTO speaker_word_notes (id, wordId, speakerId, note, updatedAt)
                            VALUES (?, ?, ?, ?, ?)
                            """.trimIndent()
                        ).use { ps ->
                            for (note in withId) {
                                ps.setLong(1, note.id)
                                ps.setLong(2, note.wordId)
                                ps.setLong(3, note.speakerId)
                                ps.setString(4, note.note)
                                ps.setLong(5, note.updatedAt)
                                ps.addBatch()
                            }
                            ps.executeBatch()
                        }
                    }
                }
            }
            markWriteChanged(DbTable.SPEAKER_WORD_NOTES)
        }

        override suspend fun deleteNote(wordId: Long, speakerId: Long) {
            withDbAccess {
                connection.prepareStatement(
                    "DELETE FROM speaker_word_notes WHERE wordId = ? AND speakerId = ?"
                ).use { ps ->
                    ps.setLong(1, wordId)
                    ps.setLong(2, speakerId)
                    ps.executeUpdate()
                }
            }
            markWriteChanged(DbTable.SPEAKER_WORD_NOTES)
        }
    }

    override fun projectDao(): ProjectDao = projectDaoImpl
    override fun wordDao(): WordDao = wordDaoImpl
    override fun speakerDao(): SpeakerDao = speakerDaoImpl
    override fun speakerRecordingDao(): SpeakerRecordingDao = speakerRecordingDaoImpl
    override fun speakerWordNoteDao(): SpeakerWordNoteDao = speakerWordNoteDaoImpl
}
