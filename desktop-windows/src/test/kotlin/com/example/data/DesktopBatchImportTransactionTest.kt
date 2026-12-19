package com.example.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis

class DesktopBatchImportTransactionTest {

    @Test
    fun `DesktopAppDatabase batch DAO methods support REPLACE conflict semantics and single Flow invalidation`() = runBlocking {
        val tempDir = Files.createTempDirectory("phonacq_desktop_batch_test").toFile()
        val dbFile = File(tempDir, "test.db")
        val db = AppDatabase.createForTest(dbFile)
        try {
            val repo = ProjectRepository(db)
            val spkId = repo.createSpeaker("桌面测试人", "女", 30, "上海", "", "")
            val projId = repo.createProject("桌面批量测试", "", listOf("一", "二", "三"), spkId)
            val words = repo.getWordsForProjectSync(projId).sortedBy { it.originalIndex }

            val emissions = AtomicInteger(0)
            val collectorJob = launch(Dispatchers.Default) {
                repo.getWordsForProjectWithSpeaker(projId, spkId)
                    .drop(1) // skip initial emission
                    .collect {
                        emissions.incrementAndGet()
                    }
            }
            delay(100)

            // Batch insert + upsert inside a single transaction
            repo.runInTransaction {
                repo.saveSpeakerRecordingsAndNotesBatch(
                    recordings = listOf(
                        SpeakerRecording(wordId = words[0].id, speakerId = spkId, recordingFile = "w0_v1.wav", durationMs = 150L, qualityStatus = "正常", avgRms = 100f, peakAmplitude = 1000),
                        SpeakerRecording(wordId = words[1].id, speakerId = spkId, recordingFile = "w1_v1.wav", durationMs = 200L, qualityStatus = "正常", avgRms = 120f, peakAmplitude = 1200),
                        SpeakerRecording(wordId = words[2].id, speakerId = spkId, recordingFile = "w2_v1.wav", durationMs = 250L, qualityStatus = null, avgRms = 140f, peakAmplitude = 1400)
                    ),
                    notes = listOf(
                        SpeakerWordNote(wordId = words[0].id, speakerId = spkId, note = "  第一条记音  ", updatedAt = 10L),
                        SpeakerWordNote(wordId = words[1].id, speakerId = spkId, note = "   ", updatedAt = 10L),
                        SpeakerWordNote(wordId = words[2].id, speakerId = spkId, note = "第三条记音", updatedAt = 10L)
                    )
                )
            }
            delay(150)
            collectorJob.cancel()

            assertEquals("w0_v1.wav", repo.getSpeakerRecording(words[0].id, spkId)?.recordingFile)
            assertEquals(null, repo.getSpeakerRecording(words[2].id, spkId)?.qualityStatus)
            assertEquals("第一条记音", repo.getSpeakerWordNote(words[0].id, spkId))
            assertEquals("", repo.getSpeakerWordNote(words[1].id, spkId))
            assertEquals("第三条记音", repo.getSpeakerWordNote(words[2].id, spkId))
            assertTrue("Expected at most 1 reactive Flow emission after single transaction, got ${emissions.get()}", emissions.get() <= 1)

            // Verify OnConflictStrategy.REPLACE semantics on (wordId, speakerId)
            db.speakerRecordingDao().insertRecordings(
                listOf(
                    SpeakerRecording(wordId = words[0].id, speakerId = spkId, recordingFile = "w0_v2.wav", durationMs = 350L, qualityStatus = "正常", avgRms = 220f, peakAmplitude = 2200)
                )
            )
            db.speakerWordNoteDao().upsertNotes(
                listOf(
                    SpeakerWordNote(wordId = words[0].id, speakerId = spkId, note = "覆盖后记音", updatedAt = 20L)
                )
            )
            assertEquals("w0_v2.wav", db.speakerRecordingDao().getRecording(words[0].id, spkId)?.recordingFile)
            assertEquals(350L, db.speakerRecordingDao().getRecording(words[0].id, spkId)?.durationMs)
            assertEquals("覆盖后记音", db.speakerWordNoteDao().getNote(words[0].id, spkId)?.note)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `benchmark 1000 recordings batch transaction vs unbatched per-row writes on Desktop JDBC`() = runBlocking {
        val tempDir = Files.createTempDirectory("phonacq_desktop_bench").toFile()
        val baselineDb = AppDatabase.createForTest(File(tempDir, "baseline.db"))
        val batchedDb = AppDatabase.createForTest(File(tempDir, "batched.db"))
        try {
            val count = 1000
            val wordTexts = List(count) { i -> "word_$i" }

            val baseRepo = ProjectRepository(baselineDb)
            val baseSpkId = baseRepo.createSpeaker("桌面基准", "男", 32, "苏州", "", "")
            val baseProjId = baseRepo.createProject("桌面基准项目", "", wordTexts, baseSpkId)
            val baseWords = baseRepo.getWordsForProjectSync(baseProjId).sortedBy { it.originalIndex }

            val baselineMs = measureTimeMillis {
                for (i in 0 until count) {
                    val w = baseWords[i]
                    baseRepo.saveSpeakerRecording(w.id, baseSpkId, "w_${w.id}.wav", 200L, "正常", 100f, 1000)
                    baseRepo.saveSpeakerWordNote(w.id, baseSpkId, "note_$i")
                }
            }

            val batchRepo = ProjectRepository(batchedDb)
            val batchSpkId = batchRepo.createSpeaker("桌面批量", "男", 32, "苏州", "", "")
            val batchProjId = batchRepo.createProject("桌面批量项目", "", wordTexts, batchSpkId)
            val batchWords = batchRepo.getWordsForProjectSync(batchProjId).sortedBy { it.originalIndex }

            val stagedRecordings = batchWords.map { w ->
                SpeakerRecording(wordId = w.id, speakerId = batchSpkId, recordingFile = "w_${w.id}.wav", durationMs = 200L, qualityStatus = "正常", avgRms = 100f, peakAmplitude = 1000)
            }
            val stagedNotes = batchWords.mapIndexed { i, w ->
                SpeakerWordNote(wordId = w.id, speakerId = batchSpkId, note = "note_$i", updatedAt = 1_700_000_000_000L)
            }

            val batchedMs = measureTimeMillis {
                batchRepo.runInTransaction {
                    batchRepo.saveSpeakerRecordingsAndNotesBatch(stagedRecordings, stagedNotes)
                }
            }

            println(
                "DESKTOP_JDBC_BENCHMARK_1000: baselineMs=$baselineMs, batchedMs=$batchedMs, " +
                    "speedup=${String.format("%.2fx", baselineMs.toDouble() / batchedMs.coerceAtLeast(1L))}"
            )

            assertEquals(count, batchedDb.speakerRecordingDao().getRecordingEntriesForSpeaker(batchSpkId).size)
            assertEquals("note_999", batchRepo.getSpeakerWordNote(batchWords.last().id, batchSpkId))
            assertTrue(
                "Expected Desktop batched write ($batchedMs ms) to be faster than unbatched ($baselineMs ms)",
                batchedMs < baselineMs
            )
        } finally {
            baselineDb.close()
            batchedDb.close()
            tempDir.deleteRecursively()
        }
    }
}
