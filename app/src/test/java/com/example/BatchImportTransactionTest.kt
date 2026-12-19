package com.example

import android.app.Application
import androidx.room.InvalidationTracker
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppDatabase
import com.example.data.ProjectRepository
import com.example.data.SpeakerRecording
import com.example.data.SpeakerWordNote
import com.example.link.RemoteWordItem
import com.example.link.WirelessSessionArchiveManager
import com.example.utils.ZipUtility
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.sin
import kotlin.system.measureTimeMillis

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BatchImportTransactionTest {

    private fun buildMono16WavBytes(sampleRate: Int = 16000, durationMs: Int = 120, freqHz: Double = 220.0): ByteArray {
        val frames = (sampleRate * durationMs) / 1000
        val dataSize = frames * 2
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(1)
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 2)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataSize)
        for (i in 0 until frames) {
            val s = (12000.0 * sin(2.0 * PI * freqHz * i / sampleRate)).toInt().toShort()
            buf.putShort(s)
        }
        return buf.array()
    }

    @Test
    fun `batch DAO methods and repository helper support REPLACE conflict semantics and note trimming`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repo = ProjectRepository(db)
            val spkId = repo.createSpeaker("测试发音人", "女", 30, "北京", "", "")
            val projId = repo.createProject("批量测试", "", listOf("词1", "词2", "词3"), spkId)
            val words = repo.getWordsForProjectSync(projId).sortedBy { it.originalIndex }

            // Direct DAO batch insert + REPLACE on (wordId, speakerId)
            db.speakerRecordingDao().insertRecordings(
                listOf(
                    SpeakerRecording(wordId = words[0].id, speakerId = spkId, recordingFile = "w0_v1.wav", durationMs = 150L, qualityStatus = "正常", avgRms = 100f, peakAmplitude = 1000),
                    SpeakerRecording(wordId = words[1].id, speakerId = spkId, recordingFile = "w1_v1.wav", durationMs = 200L, qualityStatus = "正常", avgRms = 120f, peakAmplitude = 1200)
                )
            )
            db.speakerRecordingDao().insertRecordings(
                listOf(
                    SpeakerRecording(wordId = words[0].id, speakerId = spkId, recordingFile = "w0_v2.wav", durationMs = 250L, qualityStatus = "正常", avgRms = 150f, peakAmplitude = 1500)
                )
            )
            assertEquals("w0_v2.wav", db.speakerRecordingDao().getRecording(words[0].id, spkId)?.recordingFile)
            assertEquals(250L, db.speakerRecordingDao().getRecording(words[0].id, spkId)?.durationMs)
            assertEquals("w1_v1.wav", db.speakerRecordingDao().getRecording(words[1].id, spkId)?.recordingFile)

            // Direct DAO batch upsertNotes + REPLACE on (wordId, speakerId)
            db.speakerWordNoteDao().upsertNotes(
                listOf(
                    SpeakerWordNote(wordId = words[0].id, speakerId = spkId, note = "初版记音", updatedAt = 10L),
                    SpeakerWordNote(wordId = words[1].id, speakerId = spkId, note = "第二条", updatedAt = 10L)
                )
            )
            db.speakerWordNoteDao().upsertNotes(
                listOf(
                    SpeakerWordNote(wordId = words[0].id, speakerId = spkId, note = "新版记音", updatedAt = 20L)
                )
            )
            assertEquals("新版记音", db.speakerWordNoteDao().getNote(words[0].id, spkId)?.note)
            assertEquals("第二条", db.speakerWordNoteDao().getNote(words[1].id, spkId)?.note)

            // ProjectRepository.saveSpeakerRecordingsAndNotesBatch trims notes and skips blanks
            repo.saveSpeakerRecordingsAndNotesBatch(
                recordings = listOf(
                    SpeakerRecording(wordId = words[2].id, speakerId = spkId, recordingFile = "w2.wav", durationMs = 300L, qualityStatus = "正常", avgRms = 200f, peakAmplitude = 2000)
                ),
                notes = listOf(
                    SpeakerWordNote(wordId = words[2].id, speakerId = spkId, note = "  带空格记音  ", updatedAt = 30L),
                    SpeakerWordNote(wordId = words[1].id, speakerId = spkId, note = "   \t  ", updatedAt = 30L)
                )
            )
            assertEquals("w2.wav", repo.getSpeakerRecording(words[2].id, spkId)?.recordingFile)
            assertEquals("带空格记音", repo.getSpeakerWordNote(words[2].id, spkId))
            // Blank note was skipped, preserving previous note on words[1]
            assertEquals("第二条", repo.getSpeakerWordNote(words[1].id, spkId))

            // Empty lists should be no-ops
            repo.saveSpeakerRecordingsAndNotesBatch(emptyList(), emptyList())
        } finally {
            db.close()
        }
    }

    @Test
    fun `ZipUtility importProjectArchiveZip commits recordings notes and primary speaker in one transaction`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val tmpDir = File(app.cacheDir, "zip_batch_tx_test_${System.nanoTime()}").apply { mkdirs() }
        var createdProjId: Long? = null
        try {
            val repo = ProjectRepository(db)
            val wavBytes = buildMono16WavBytes(durationMs = 150)

            val wordCount = 12
            val itemsSpk1 = (1..wordCount).joinToString(",") { i ->
                val id = "I%02d".format(i)
                val noteField = if (i % 2 == 0) """, "speaker_note": "  SPK1_note_$i  " """ else ""
                """"$id": { "label": "词$i", "group": "组A", "path": "audio/SPK01/$id.wav"$noteField }"""
            }
            val itemsSpk2 = (1..wordCount).joinToString(",") { i ->
                val id = "I%02d".format(i)
                val noteField = if (i % 3 == 0) """, "speaker_note": "SPK2_note_$i" """ else ""
                """"$id": { "label": "词$i", "group": "组A", "path": "audio/SPK02/$id.wav"$noteField }"""
            }
            val projectJson = """
                {
                  "version": "1.0",
                  "active_speaker_id": "SPK02",
                  "wordlist_title": "批量事务归档测试",
                  "speakers": {
                    "SPK01": { "id": "SPK01", "name": "发音人甲", "project_groups": ["组A"], "items": { $itemsSpk1 } },
                    "SPK02": { "id": "SPK02", "name": "发音人乙", "project_groups": ["组A"], "items": { $itemsSpk2 } }
                  }
                }
            """.trimIndent()

            val zipFile = File(tmpDir, "batch_archive.teproj")
            ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                zos.putNextEntry(ZipEntry("project.json"))
                zos.write(projectJson.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                for (i in 1..wordCount) {
                    val id = "I%02d".format(i)
                    zos.putNextEntry(ZipEntry("audio/SPK01/$id.wav"))
                    zos.write(wavBytes)
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("audio/SPK02/$id.wav"))
                    zos.write(wavBytes)
                    zos.closeEntry()
                }
            }

            val recInvalidations = AtomicInteger(0)
            val noteInvalidations = AtomicInteger(0)
            val observer = object : InvalidationTracker.Observer(arrayOf("speaker_recordings", "speaker_word_notes")) {
                override fun onInvalidated(tables: Set<String>) {
                    if ("speaker_recordings" in tables) recInvalidations.incrementAndGet()
                    if ("speaker_word_notes" in tables) noteInvalidations.incrementAndGet()
                }
            }
            db.invalidationTracker.addObserver(observer)

            val summary = FileInputStream(zipFile).use { fis ->
                ZipUtility.importProjectArchiveZip(app, repo, fis)
            }
            db.invalidationTracker.refreshVersionsSync()
            db.invalidationTracker.removeObserver(observer)

            assertTrue(summary.message, summary.success)
            createdProjId = summary.projectId
            assertEquals(wordCount, summary.wordCount)
            assertEquals(wordCount * 2, summary.wavCount)
            assertEquals(2, summary.speakerCount)

            val project = repo.getProjectById(createdProjId)!!
            assertEquals(summary.primarySpeakerId, project.speakerId)
            val spk2 = db.speakerDao().getAllSpeakersSync().first { it.name == "发音人乙" }
            assertEquals(spk2.id, project.speakerId)

            val spk1 = db.speakerDao().getAllSpeakersSync().first { it.name == "发音人甲" }
            val spk1Words = repo.getWordsForProjectWithSpeakerSync(createdProjId, spk1.id).sortedBy { it.originalIndex }
            assertEquals(wordCount, spk1Words.count { it.isRecorded })
            assertEquals("SPK1_note_2", spk1Words[1].speakerNote)
            assertEquals("", spk1Words[0].speakerNote)

            // Reactive invalidations must fire at most once per table (not 24 times!)
            assertTrue("Expected <= 1 speaker_recordings invalidation, got ${recInvalidations.get()}", recInvalidations.get() <= 1)
            assertTrue("Expected <= 1 speaker_word_notes invalidation, got ${noteInvalidations.get()}", noteInvalidations.get() <= 1)
        } finally {
            createdProjId?.let { File(app.getExternalFilesDir(null), "project_$it").deleteRecursively() }
            tmpDir.deleteRecursively()
            db.close()
        }
    }

    @Test
    fun `ZipUtility importProjectArchiveZip writes zero recording or note rows when cancelled before commit`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val tmpDir = File(app.cacheDir, "zip_cancel_tx_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            val repo = ProjectRepository(db)
            val wavBytes = buildMono16WavBytes(durationMs = 120)
            val wordCount = 40
            val items = (1..wordCount).joinToString(",") { i ->
                val id = "I%02d".format(i)
                """"$id": { "label": "词$i", "group": "组A", "path": "audio/$id.wav", "speaker_note": "note_$i" }"""
            }
            val projectJson = """
                {
                  "version": "1.0",
                  "active_speaker_id": "SPK01",
                  "wordlist_title": "取消回滚测试",
                  "speakers": {
                    "SPK01": { "id": "SPK01", "name": "发音人甲", "project_groups": ["组A"], "items": { $items } }
                  }
                }
            """.trimIndent()
            val zipFile = File(tmpDir, "cancel_archive.teproj")
            ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                zos.putNextEntry(ZipEntry("project.json"))
                zos.write(projectJson.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                for (i in 1..wordCount) {
                    val id = "I%02d".format(i)
                    zos.putNextEntry(ZipEntry("audio/$id.wav"))
                    zos.write(wavBytes)
                    zos.closeEntry()
                }
            }

            val recInvalidations = AtomicInteger(0)
            val noteInvalidations = AtomicInteger(0)
            val projectCreated = CompletableDeferred<Unit>()
            val observer = object : InvalidationTracker.Observer(arrayOf("projects", "speaker_recordings", "speaker_word_notes")) {
                override fun onInvalidated(tables: Set<String>) {
                    if ("projects" in tables && !projectCreated.isCompleted) {
                        projectCreated.complete(Unit)
                    }
                    if ("speaker_recordings" in tables) recInvalidations.incrementAndGet()
                    if ("speaker_word_notes" in tables) noteInvalidations.incrementAndGet()
                }
            }
            db.invalidationTracker.addObserver(observer)

            var caughtCancellation = false
            val job = launch {
                try {
                    FileInputStream(zipFile).use { fis ->
                        ZipUtility.importProjectArchiveZip(app, repo, fis)
                    }
                } catch (_: CancellationException) {
                    caughtCancellation = true
                }
            }
            projectCreated.await()
            job.cancel()
            job.join()
            db.invalidationTracker.refreshVersionsSync()
            db.invalidationTracker.removeObserver(observer)

            assertTrue("Expected CancellationException to be thrown", caughtCancellation)
            assertEquals("Zero speaker_recordings invalidations expected on cancelled import", 0, recInvalidations.get())
            assertEquals("Zero speaker_word_notes invalidations expected on cancelled import", 0, noteInvalidations.get())
            assertTrue("Rollback cleanup must delete partially created project", db.projectDao().getAllProjectsSync().isEmpty())
            assertTrue("Zero recording rows should remain", db.speakerRecordingDao().getAllProjectRecordingEntries().isEmpty())
        } finally {
            tmpDir.deleteRecursively()
            db.close()
        }
    }

    @Test
    fun `WirelessSessionArchiveManager importCapsuleAsLocalProject commits in one transaction and rethrows CancellationException`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val tmpDir = File(app.cacheDir, "capsule_batch_tx_test_${System.nanoTime()}").apply { mkdirs() }
        var importedProjId: Long? = null
        try {
            val repo = ProjectRepository(db)
            val wavFile = File(tmpDir, "take.wav").apply { writeBytes(buildMono16WavBytes(durationMs = 150)) }
            val remoteWords = (1..10).map { i ->
                RemoteWordItem(seqPos = i - 1, wordId = i.toLong(), text = "词$i", remark = "r$i", groupName = "G1", isRecorded = true)
            }
            var lastWavFile: File? = null
            for (i in 0 until 10) {
                lastWavFile = WirelessSessionArchiveManager.archiveTakeIntoCapsule(
                    context = app,
                    sessionCode = "BATCH01",
                    projectName = "胶囊批量测试",
                    speakerName = "林老师",
                    speakerGender = "男",
                    speakerAge = 45,
                    speakerDialect = "苏州",
                    allSnapshotWords = remoteWords,
                    seqPos = i,
                    wordText = "词${i + 1}",
                    wordRemark = "r${i + 1}",
                    wordGroup = "G1",
                    speakerNote = if (i % 2 == 0) "  胶囊记音_$i  " else "   ",
                    sourceWavFile = wavFile,
                    deleteSourceAfterCopy = false
                )
            }
            val dir = lastWavFile!!.parentFile!!.parentFile!!

            val recInvalidations = AtomicInteger(0)
            val noteInvalidations = AtomicInteger(0)
            val observer = object : InvalidationTracker.Observer(arrayOf("speaker_recordings", "speaker_word_notes")) {
                override fun onInvalidated(tables: Set<String>) {
                    if ("speaker_recordings" in tables) recInvalidations.incrementAndGet()
                    if ("speaker_word_notes" in tables) noteInvalidations.incrementAndGet()
                }
            }
            db.invalidationTracker.addObserver(observer)

            val res = WirelessSessionArchiveManager.importCapsuleAsLocalProject(app, repo, dir)
            db.invalidationTracker.refreshVersionsSync()
            db.invalidationTracker.removeObserver(observer)

            assertTrue("Capsule import failed: ${res.exceptionOrNull()}", res.isSuccess)
            importedProjId = res.getOrThrow()
            val proj = repo.getProjectById(importedProjId)!!
            val words = repo.getWordsForProjectWithSpeakerSync(importedProjId, proj.speakerId).sortedBy { it.originalIndex }
            assertEquals(10, words.count { it.isRecorded })
            assertEquals("胶囊记音_0", words[0].speakerNote)
            assertEquals("", words[1].speakerNote)
            assertTrue("Expected <= 1 speaker_recordings invalidation, got ${recInvalidations.get()}", recInvalidations.get() <= 1)
            assertTrue("Expected <= 1 speaker_word_notes invalidation, got ${noteInvalidations.get()}", noteInvalidations.get() <= 1)

            // Verify LINK-BUG-13: CancellationException is rethrown, not wrapped in Result.failure
            var cancellationRethrown = false
            val cancelJob = launch {
                cancel()
                try {
                    WirelessSessionArchiveManager.importCapsuleAsLocalProject(app, repo, dir)
                } catch (_: CancellationException) {
                    cancellationRethrown = true
                }
            }
            cancelJob.join()
            assertTrue("CancellationException must be rethrown by importCapsuleAsLocalProject", cancellationRethrown)
        } finally {
            importedProjId?.let { File(app.getExternalFilesDir(null), "project_$it").deleteRecursively() }
            WirelessSessionArchiveManager.archivesRootDir(app).deleteRecursively()
            tmpDir.deleteRecursively()
            db.close()
        }
    }

    @Test
    fun `benchmark 1000 recordings batch transaction vs unbatched per-row writes on Android Room`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dbDir = File(System.getProperty("java.io.tmpdir"), "pa_rb_${System.nanoTime()}").apply { mkdirs() }
        val baselineDbFile = File(dbDir, "baseline.db")
        val batchedDbFile = File(dbDir, "batched.db")
        val baselineDb = Room.databaseBuilder(app, AppDatabase::class.java, baselineDbFile.absolutePath)
            .allowMainThreadQueries()
            .build()
        val batchedDb = Room.databaseBuilder(app, AppDatabase::class.java, batchedDbFile.absolutePath)
            .allowMainThreadQueries()
            .build()
        try {
            val count = 1000
            val wordTexts = List(count) { i -> "word_$i" }

            val baselineRepo = ProjectRepository(baselineDb)
            val baseSpkId = baselineRepo.createSpeaker("基准发音人", "女", 28, "北京", "", "")
            val baseProjId = baselineRepo.createProject("基准项目", "", wordTexts, baseSpkId)
            val baseWords = baselineRepo.getWordsForProjectSync(baseProjId).sortedBy { it.originalIndex }

            val baseInvalidations = AtomicInteger(0)
            val baseObs = object : InvalidationTracker.Observer(arrayOf("speaker_recordings", "speaker_word_notes")) {
                override fun onInvalidated(tables: Set<String>) {
                    baseInvalidations.incrementAndGet()
                }
            }
            baselineDb.invalidationTracker.addObserver(baseObs)
            val baselineMs = measureTimeMillis {
                for (i in 0 until count) {
                    val w = baseWords[i]
                    baselineRepo.saveSpeakerRecording(w.id, baseSpkId, "w_${w.id}.wav", 200L, "正常", 100f, 1000)
                    baselineRepo.saveSpeakerWordNote(w.id, baseSpkId, "note_$i")
                }
            }
            baselineDb.invalidationTracker.refreshVersionsSync()
            baselineDb.invalidationTracker.removeObserver(baseObs)

            val batchedRepo = ProjectRepository(batchedDb)
            val batchSpkId = batchedRepo.createSpeaker("批量发音人", "女", 28, "北京", "", "")
            val batchProjId = batchedRepo.createProject("批量项目", "", wordTexts, batchSpkId)
            val batchWords = batchedRepo.getWordsForProjectSync(batchProjId).sortedBy { it.originalIndex }

            val stagedRecordings = batchWords.map { w ->
                SpeakerRecording(wordId = w.id, speakerId = batchSpkId, recordingFile = "w_${w.id}.wav", durationMs = 200L, qualityStatus = "正常", avgRms = 100f, peakAmplitude = 1000)
            }
            val stagedNotes = batchWords.mapIndexed { i, w ->
                SpeakerWordNote(wordId = w.id, speakerId = batchSpkId, note = "note_$i", updatedAt = 1_700_000_000_000L)
            }

            val batchInvalidations = AtomicInteger(0)
            val batchObs = object : InvalidationTracker.Observer(arrayOf("speaker_recordings", "speaker_word_notes")) {
                override fun onInvalidated(tables: Set<String>) {
                    batchInvalidations.incrementAndGet()
                }
            }
            batchedDb.invalidationTracker.addObserver(batchObs)
            val batchedMs = measureTimeMillis {
                batchedRepo.runInTransaction {
                    batchedRepo.saveSpeakerRecordingsAndNotesBatch(stagedRecordings, stagedNotes)
                }
            }
            batchedDb.invalidationTracker.refreshVersionsSync()
            batchedDb.invalidationTracker.removeObserver(batchObs)

            println(
                "ANDROID_ROOM_BENCHMARK_1000: baselineMs=$baselineMs, batchedMs=$batchedMs, " +
                    "speedup=${String.format("%.2fx", baselineMs.toDouble() / batchedMs.coerceAtLeast(1L))}, " +
                    "baselineInvalidations=${baseInvalidations.get()}, batchedInvalidations=${batchInvalidations.get()}"
            )

            assertEquals(count, batchedDb.speakerRecordingDao().getRecordingEntriesForSpeaker(batchSpkId).size)
            assertEquals("note_999", batchedRepo.getSpeakerWordNote(batchWords.last().id, batchSpkId))
            assertTrue(
                "Expected batched write ($batchedMs ms) to be faster than unbatched ($baselineMs ms)",
                batchedMs < baselineMs
            )
            assertTrue(
                "Expected batched invalidations (${batchInvalidations.get()}) <= 1",
                batchInvalidations.get() <= 1
            )
        } finally {
            baselineDb.close()
            batchedDb.close()
            dbDir.deleteRecursively()
        }
    }
}
