package com.example

import android.app.Application
import android.os.Looper
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppDatabase
import com.example.data.Project
import com.example.data.ProjectRepository
import com.example.data.Speaker
import com.example.data.SpeakerRecording
import com.example.data.SpeakerWordNote
import com.example.data.Word
import com.example.utils.ExportOptions
import com.example.utils.ExportSummary
import com.example.utils.WordImageManager
import com.example.viewmodel.RecordingViewModel
import com.example.viewmodel.executeExportProjectAsZip
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BatchProjectQueriesTest {

    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var repo: ProjectRepository
    private val queryExecutor = Executors.newSingleThreadExecutor()
    private val recordingQueries = AtomicBoolean(false)
    private val executedSql = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCallback(
                RoomDatabase.QueryCallback { sqlQuery, _ ->
                    if (recordingQueries.get()) {
                        val normalized = sqlQuery.trim().uppercase()
                        if (normalized.startsWith("SELECT")) {
                            executedSql.add(sqlQuery)
                        }
                    }
                },
                queryExecutor
            )
            .build()
        repo = ProjectRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
        queryExecutor.shutdownNow()
    }

    private suspend fun <T> countSelectQueries(block: suspend () -> T): Pair<T, Int> {
        // Flush any pending query callbacks from prior setup statements
        queryExecutor.submit {}.get()
        executedSql.clear()
        recordingQueries.set(true)
        val result = try {
            block()
        } finally {
            queryExecutor.submit {}.get()
            recordingQueries.set(false)
        }
        return result to executedSql.size
    }

    private fun countWordsSelectQueries(): Int =
        executedSql.count { sql -> Regex("""\bFROM\s+words\b""", RegexOption.IGNORE_CASE).containsMatchIn(sql) }

    private suspend fun legacyMultiSpeakerWordPairs(
        projectId: Long,
        speakers: List<Speaker>
    ): List<Pair<Speaker, List<Word>>> {
        val recordedIds = repo.getRecordedSpeakerIdsInProjectSync(projectId)
        if (recordedIds.isEmpty()) return emptyList()
        val result = ArrayList<Pair<Speaker, List<Word>>>()
        for (spk in speakers) {
            if (spk.id !in recordedIds) continue
            val spkWords = repo.getWordsForProjectWithSpeakerSync(projectId, spk.id)
            if (spkWords.any { it.isRecorded && !it.recordingFile.isNullOrEmpty() }) {
                result.add(spk to spkWords)
            }
        }
        return result
    }

    @Test
    fun `batch multi-speaker word pairs matches legacy join across all fields and edge cases`() = runBlocking {
        val targetProjectId = db.projectDao().insertProject(Project(name = "Target Dialect"))
        val otherProjectId = db.projectDao().insertProject(Project(name = "Other Dialect"))

        val s1Id = db.speakerDao().insertSpeaker(Speaker(name = "SpeakerA", gender = "女", age = 30, dialect = "苏州"))
        val s2Id = db.speakerDao().insertSpeaker(Speaker(name = "SpeakerB", gender = "男", age = 45, dialect = "杭州"))
        val s3Id = db.speakerDao().insertSpeaker(Speaker(name = "SpeakerNoRec", gender = "女", age = 22, dialect = "宁波"))
        val s4Id = db.speakerDao().insertSpeaker(Speaker(name = "SpeakerEmptyFileOnly", gender = "男", age = 50, dialect = "绍兴"))
        val s5Id = db.speakerDao().insertSpeaker(Speaker(name = "SpeakerMixedEmpty", gender = "女", age = 38, dialect = "无锡"))

        val speakersById = db.speakerDao().getAllSpeakersSync().associateBy { it.id }
        // Deliberately non-sorted custom speaker order to verify ordering preservation
        val customSpeakersOrder = listOf(
            speakersById.getValue(s3Id),
            speakersById.getValue(s1Id),
            speakersById.getValue(s4Id),
            speakersById.getValue(s5Id),
            speakersById.getValue(s2Id)
        )

        // Insert words out of originalIndex order AND with stale legacy recording columns on `words`
        val wIdx2Id = db.wordDao().insertWord(
            Word(
                projectId = targetProjectId,
                text = "风",
                originalIndex = 2,
                isRecorded = true,
                recordingFile = "stale_2.wav",
                recordedAt = 99999L,
                durationMs = 888L,
                qualityStatus = "旧状态",
                avgRms = 42.5f,
                peakAmplitude = 12345,
                remark = "古清平",
                groupName = "阴平",
                speakerNote = "stale_word_note",
                imagePath = "img_2.png"
            )
        )
        val wIdx0Id = db.wordDao().insertWord(
            Word(
                projectId = targetProjectId,
                text = "巴",
                originalIndex = 0,
                isRecorded = true,
                recordingFile = "stale_0.wav",
                recordedAt = 11111L,
                durationMs = 777L,
                qualityStatus = "旧状态0",
                avgRms = 11.5f,
                peakAmplitude = 4321,
                remark = "pa55",
                groupName = "阴平",
                speakerNote = "stale_note_0",
                imagePath = ""
            )
        )
        val wIdx1Id = db.wordDao().insertWord(
            Word(
                projectId = targetProjectId,
                text = "诗",
                originalIndex = 1,
                remark = "si55",
                groupName = "阴平"
            )
        )
        val otherWordId = db.wordDao().insertWord(
            Word(projectId = otherProjectId, text = "别词", originalIndex = 0)
        )

        // Recordings for s1 (w0, w2), s2 (w0, w1), s4 (empty file only), s5 (empty file on w0 + valid on w1), plus other project
        db.speakerRecordingDao().insertRecording(
            SpeakerRecording(
                wordId = wIdx0Id,
                speakerId = s1Id,
                recordingFile = "w0_s1.wav",
                recordedAt = 1001L,
                durationMs = 640L,
                qualityStatus = "正常",
                avgRms = 1200.5f,
                peakAmplitude = 18000
            )
        )
        db.speakerRecordingDao().insertRecording(
            SpeakerRecording(
                wordId = wIdx2Id,
                speakerId = s1Id,
                recordingFile = "w2_s1.wav",
                recordedAt = 1002L,
                durationMs = 520L,
                qualityStatus = null,
                avgRms = 900.25f,
                peakAmplitude = 14000
            )
        )
        db.speakerRecordingDao().insertRecording(
            SpeakerRecording(
                wordId = wIdx0Id,
                speakerId = s2Id,
                recordingFile = "w0_s2.wav",
                recordedAt = 2001L,
                durationMs = 710L,
                qualityStatus = "音量过低",
                avgRms = 300.0f,
                peakAmplitude = 5000
            )
        )
        db.speakerRecordingDao().insertRecording(
            SpeakerRecording(
                wordId = wIdx1Id,
                speakerId = s2Id,
                recordingFile = "w1_s2.wav",
                recordedAt = 2002L,
                durationMs = 590L,
                qualityStatus = "正常",
                avgRms = 1500.0f,
                peakAmplitude = 21000
            )
        )
        db.speakerRecordingDao().insertRecording(
            SpeakerRecording(
                wordId = wIdx0Id,
                speakerId = s4Id,
                recordingFile = "",
                recordedAt = 4001L,
                durationMs = 100L,
                qualityStatus = "正常",
                avgRms = 100f,
                peakAmplitude = 1000
            )
        )
        db.speakerRecordingDao().insertRecording(
            SpeakerRecording(
                wordId = wIdx0Id,
                speakerId = s5Id,
                recordingFile = "",
                recordedAt = 5001L,
                durationMs = 100L,
                qualityStatus = "正常",
                avgRms = 100f,
                peakAmplitude = 1000
            )
        )
        db.speakerRecordingDao().insertRecording(
            SpeakerRecording(
                wordId = wIdx1Id,
                speakerId = s5Id,
                recordingFile = "w1_s5.wav",
                recordedAt = 5002L,
                durationMs = 600L,
                qualityStatus = "正常",
                avgRms = 1100f,
                peakAmplitude = 15000
            )
        )
        db.speakerRecordingDao().insertRecording(
            SpeakerRecording(
                wordId = otherWordId,
                speakerId = s3Id,
                recordingFile = "other.wav",
                recordedAt = 9000L,
                durationMs = 500L,
                qualityStatus = "正常",
                avgRms = 1000f,
                peakAmplitude = 12000
            )
        )

        // Speaker notes on both recorded and unrecorded words, plus on excluded speaker and other project
        db.speakerWordNoteDao().upsertNote(SpeakerWordNote(wordId = wIdx0Id, speakerId = s1Id, note = "s1_rec_note"))
        db.speakerWordNoteDao().upsertNote(SpeakerWordNote(wordId = wIdx1Id, speakerId = s1Id, note = "s1_unrec_note"))
        db.speakerWordNoteDao().upsertNote(SpeakerWordNote(wordId = wIdx2Id, speakerId = s3Id, note = "s3_note"))
        db.speakerWordNoteDao().upsertNote(SpeakerWordNote(wordId = otherWordId, speakerId = s1Id, note = "other_note"))

        val legacy = legacyMultiSpeakerWordPairs(targetProjectId, customSpeakersOrder)
        val (batched, batchQueries) = countSelectQueries {
            repo.getMultiSpeakerWordPairsForProjectSync(targetProjectId, customSpeakersOrder)
        }

        assertTrue("Expected <= 3 SQLite SELECT queries, got $batchQueries", batchQueries <= 3)
        assertEquals(listOf(s1Id, s5Id, s2Id), batched.map { it.first.id })
        assertEquals(legacy, batched)

        // Explicitly verify unrecorded word cleared all stale recording columns while preserving speakerNote
        val s1Words = batched.first { it.first.id == s1Id }.second
        assertEquals(listOf(0, 1, 2), s1Words.map { it.originalIndex })
        val s1UnrecordedW1 = s1Words[1]
        assertEquals(false, s1UnrecordedW1.isRecorded)
        assertEquals(null, s1UnrecordedW1.recordingFile)
        assertEquals(null, s1UnrecordedW1.recordedAt)
        assertEquals(0L, s1UnrecordedW1.durationMs)
        assertEquals(null, s1UnrecordedW1.qualityStatus)
        assertEquals(0f, s1UnrecordedW1.avgRms)
        assertEquals(0, s1UnrecordedW1.peakAmplitude)
        assertEquals("s1_unrec_note", s1UnrecordedW1.speakerNote)

        // Verify dedicated word speaker count query matches full pairs and runs in 1 query
        val expectedWordCounts = mapOf(
            wIdx0Id to 2, // s1, s2 (s4 and s5 have empty recordingFile on w0)
            wIdx1Id to 2, // s2, s5
            wIdx2Id to 1  // s1
        )
        val (wordCounts, countQueries) = countSelectQueries {
            repo.getRecordedSpeakerCountsByWordSync(targetProjectId)
        }
        assertEquals("Expected exactly 1 SQLite SELECT query for word counts", 1, countQueries)
        assertEquals(expectedWordCounts, wordCounts)

        // Verify per-speaker recorded counts exclude empty recordingFile rows (s4 excluded, s5 counted as 1)
        val (speakerCounts, speakerCountQueries) = countSelectQueries {
            repo.getRecordedSpeakerCountsForProjectSync(targetProjectId, customSpeakersOrder)
        }
        assertEquals("Expected exactly 1 SQLite SELECT query for speaker counts", 1, speakerCountQueries)
        assertEquals(
            listOf(s1Id to 2, s5Id to 1, s2Id to 2),
            speakerCounts.map { it.first.id to it.second }
        )
    }

    @Test
    fun `constant query count regression test holds across increasing speaker counts`() = runBlocking {
        val projectId = db.projectDao().insertProject(Project(name = "Scaling Project"))
        val words = (0 until 50).map { idx ->
            Word(projectId = projectId, text = "词$idx", originalIndex = idx)
        }
        db.wordDao().insertWords(words)
        val insertedWords = db.wordDao().getWordsForProjectSync(projectId)

        val allSpeakers = ArrayList<Speaker>()
        for (sIdx in 1..15) {
            val spkId = db.speakerDao().insertSpeaker(
                Speaker(name = "Spk_$sIdx", gender = if (sIdx % 2 == 0) "男" else "女", age = 20 + sIdx, dialect = "吴语")
            )
            val spk = db.speakerDao().getSpeakerById(spkId)!!
            allSpeakers.add(spk)
            // Record for first 12 speakers; leave last 3 unrecorded
            if (sIdx <= 12) {
                for (wIdx in 0 until 20) {
                    val word = insertedWords[(wIdx + sIdx) % insertedWords.size]
                    db.speakerRecordingDao().insertRecording(
                        SpeakerRecording(
                            wordId = word.id,
                            speakerId = spkId,
                            recordingFile = "w_${word.id}_s_$spkId.wav",
                            durationMs = 500L
                        )
                    )
                }
            }
        }

        val (pairs, pairQueryCount) = countSelectQueries {
            repo.getMultiSpeakerWordPairsForProjectSync(projectId, allSpeakers)
        }
        assertEquals(12, pairs.size)
        assertTrue(
            "Regression: getMultiSpeakerWordPairsForProjectSync executed $pairQueryCount SELECTs (max 3 allowed)",
            pairQueryCount <= 3
        )

        val (wordCounts, wordCountQueries) = countSelectQueries {
            repo.getRecordedSpeakerCountsByWordSync(projectId)
        }
        assertEquals(1, wordCountQueries)
        assertTrue(wordCounts.isNotEmpty())

        val (speakerCounts, speakerCountQueries) = countSelectQueries {
            repo.getRecordedSpeakerCountsForProjectSync(projectId, allSpeakers)
        }
        assertEquals(1, speakerCountQueries)
        assertEquals(12, speakerCounts.size)
        assertTrue(speakerCounts.all { it.second == 20 })
    }

    @Test
    fun `benchmark compares legacy S+1 join loop against batched 3-query and 1-query count on 20 speakers x 1000 words`() = runBlocking {
        val speakerCount = 20
        val wordCount = 1000
        val projectId = db.projectDao().insertProject(Project(name = "Large Dialect Corpus"))

        db.wordDao().insertWords(
            (0 until wordCount).map { idx ->
                Word(projectId = projectId, text = "字$idx", originalIndex = idx, groupName = "组${idx % 4}")
            }
        )
        val insertedWords = db.wordDao().getWordsForProjectSync(projectId)
        val speakers = ArrayList<Speaker>(speakerCount)

        for (sIdx in 0 until speakerCount) {
            val spkId = db.speakerDao().insertSpeaker(
                Speaker(name = "发音人$sIdx", gender = if (sIdx % 2 == 0) "女" else "男", age = 25 + sIdx, dialect = "方言点$sIdx")
            )
            speakers.add(db.speakerDao().getSpeakerById(spkId)!!)
        }

        // Populate 50% recordings (10,000 rows) + 10% notes (2,000 rows) inside a single transaction
        repo.runInTransaction {
            for ((sIdx, spk) in speakers.withIndex()) {
                for (wIdx in 0 until wordCount) {
                    if ((wIdx + sIdx) % 2 == 0) {
                        db.speakerRecordingDao().insertRecording(
                            SpeakerRecording(
                                wordId = insertedWords[wIdx].id,
                                speakerId = spk.id,
                                recordingFile = "w_${insertedWords[wIdx].id}_s_${spk.id}.wav",
                                recordedAt = 1_700_000_000_000L + wIdx,
                                durationMs = 450L + (wIdx % 300),
                                qualityStatus = "正常",
                                avgRms = 1100f,
                                peakAmplitude = 16000
                            )
                        )
                    }
                    if (wIdx % 10 == sIdx % 10) {
                        db.speakerWordNoteDao().upsertNote(
                            SpeakerWordNote(
                                wordId = insertedWords[wIdx].id,
                                speakerId = spk.id,
                                note = "note_${sIdx}_$wIdx"
                            )
                        )
                    }
                }
            }
        }

        val legacyStartNs = System.nanoTime()
        val (legacyPairs, legacyQueries) = countSelectQueries {
            legacyMultiSpeakerWordPairs(projectId, speakers)
        }
        val legacyMs = (System.nanoTime() - legacyStartNs) / 1_000_000.0

        val batchStartNs = System.nanoTime()
        val (batchedPairs, batchQueries) = countSelectQueries {
            repo.getMultiSpeakerWordPairsForProjectSync(projectId, speakers)
        }
        val batchMs = (System.nanoTime() - batchStartNs) / 1_000_000.0

        val countStartNs = System.nanoTime()
        val (wordCounts, countQueries) = countSelectQueries {
            repo.getRecordedSpeakerCountsByWordSync(projectId)
        }
        val countMs = (System.nanoTime() - countStartNs) / 1_000_000.0

        println(
            "BENCHMARK (20 speakers x 1000 words): " +
                "legacy=${legacyQueries} queries (${String.format("%.1f", legacyMs)} ms), " +
                "batched=${batchQueries} queries (${String.format("%.1f", batchMs)} ms), " +
                "wordCounts=${countQueries} query (${String.format("%.1f", countMs)} ms)"
        )

        assertEquals(speakerCount + 1, legacyQueries)
        assertTrue("Batched pair load must run <= 3 queries, got $batchQueries", batchQueries <= 3)
        assertEquals("Word count query must run exactly 1 query", 1, countQueries)
        assertEquals(legacyPairs, batchedPairs)

        val expectedWordCounts = HashMap<Long, Int>(wordCount * 2)
        for ((_, wList) in legacyPairs) {
            for (w in wList) {
                if (w.isRecorded && !w.recordingFile.isNullOrEmpty()) {
                    expectedWordCounts[w.id] = (expectedWordCounts[w.id] ?: 0) + 1
                }
            }
        }
        assertEquals(expectedWordCounts, wordCounts)
    }

    @Test
    fun `executeExportProjectAsZip uses batched queries and preserves single-speaker fallback`() = runBlocking {
        val projectId = db.projectDao().insertProject(Project(name = "ExportBatchProj"))
        val emptyProjectId = db.projectDao().insertProject(Project(name = "EmptyExportProj"))
        val project = db.projectDao().getProjectById(projectId)!!
        val emptyProject = db.projectDao().getProjectById(emptyProjectId)!!

        val w1 = db.wordDao().insertWord(Word(projectId = projectId, text = "天", originalIndex = 0))
        db.wordDao().insertWord(Word(projectId = emptyProjectId, text = "地", originalIndex = 0))

        for (i in 1..5) {
            val spkId = db.speakerDao().insertSpeaker(
                Speaker(name = "ExpSpk$i", gender = "女", age = 20 + i, dialect = "北京")
            )
            db.speakerRecordingDao().insertRecording(
                SpeakerRecording(wordId = w1, speakerId = spkId, recordingFile = "missing_$i.wav", durationMs = 400L)
            )
        }

        val vm = RecordingViewModel(app, repo)
        // Pump Robolectric main looper until allSpeakers StateFlow emits all 5 speakers
        val deadlineMs = System.currentTimeMillis() + 5_000L
        while (vm.allSpeakers.value.size < 5 && System.currentTimeMillis() < deadlineMs) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20L)
        }
        assertEquals(5, vm.allSpeakers.value.size)

        // Verify ViewModel batch & count helpers run in constant query counts
        val (vmPairs, vmPairQueries) = countSelectQueries {
            vm.getProjectMultiSpeakerWordPairs(projectId)
        }
        assertEquals(5, vmPairs.size)
        assertTrue("Expected <= 3 SELECT queries for ViewModel.getProjectMultiSpeakerWordPairs, got $vmPairQueries", vmPairQueries <= 3)

        val (vmWordCounts, vmWordCountQueries) = countSelectQueries {
            vm.getRecordedSpeakerCountsByWord(projectId)
        }
        assertEquals(mapOf(w1 to 5), vmWordCounts)
        assertEquals(1, vmWordCountQueries)

        val (vmSpeakerCounts, vmSpeakerCountQueries) = countSelectQueries {
            vm.getProjectRecordedSpeakerCounts(projectId)
        }
        assertEquals(5, vmSpeakerCounts.size)
        assertEquals(1, vmSpeakerCountQueries)

        val zipOut = ByteArrayOutputStream()
        val done = CompletableDeferred<ExportSummary>()
        val (_, exportQueries) = countSelectQueries {
            vm.executeExportProjectAsZip(
                project = project,
                options = ExportOptions(exportAllSpeakers = true, includeAudio = false, includePraatTextGrid = false),
                outputStream = zipOut
            ) { summary ->
                done.complete(summary)
            }
            val exportDeadline = System.currentTimeMillis() + 10_000L
            while (!done.isCompleted && System.currentTimeMillis() < exportDeadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(20L)
            }
            withTimeout(1_000L) { done.await() }
        }
        assertTrue("Multi-speaker export should use <= 3 SQLite SELECT queries, got $exportQueries", exportQueries <= 3)
        assertTrue("Exported ZIP should contain entries", zipEntryCount(zipOut.toByteArray()) > 0)

        // Fallback when 0 speakers have recordings in emptyProject
        val fallbackOut = ByteArrayOutputStream()
        val fallbackDone = CompletableDeferred<ExportSummary>()
        vm.executeExportProjectAsZip(
            project = emptyProject,
            options = ExportOptions(exportAllSpeakers = true, includeAudio = false, includePraatTextGrid = false),
            outputStream = fallbackOut
        ) { summary ->
            fallbackDone.complete(summary)
        }
        val fallbackDeadline = System.currentTimeMillis() + 10_000L
        while (!fallbackDone.isCompleted && System.currentTimeMillis() < fallbackDeadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20L)
        }
        val fallbackSummary = withTimeout(1_000L) { fallbackDone.await() }
        assertTrue("Fallback export should succeed: ${fallbackSummary.message}", fallbackSummary.success)
        assertTrue("Fallback ZIP should contain entries", zipEntryCount(fallbackOut.toByteArray()) > 0)
    }

    @Test
    fun `getAllProjectImagePathsMap filters blank values preserves untrimmed filenames and runs in 1 query`() = runBlocking {
        val p1 = db.projectDao().insertProject(Project(name = "ImgProj1"))
        val p2 = db.projectDao().insertProject(Project(name = "ImgProj2"))
        val p3 = db.projectDao().insertProject(Project(name = "ImgProjEmpty"))

        db.wordDao().insertWords(
            listOf(
                Word(projectId = p1, text = "一", originalIndex = 0, imagePath = "a.jpg"),
                Word(projectId = p1, text = "二", originalIndex = 1, imagePath = "a.jpg"), // duplicate
                Word(projectId = p1, text = "三", originalIndex = 2, imagePath = " untrimmed.jpg "), // valid untrimmed
                Word(projectId = p1, text = "四", originalIndex = 3, imagePath = ""),
                Word(projectId = p1, text = "五", originalIndex = 4, imagePath = "   \t "),
                Word(projectId = p2, text = "六", originalIndex = 0, imagePath = "a.jpg"),
                Word(projectId = p2, text = "七", originalIndex = 1, imagePath = "b.png"),
                Word(projectId = p3, text = "八", originalIndex = 0, imagePath = "   ")
            )
        )

        val (map, selectCount) = countSelectQueries {
            repo.getAllProjectImagePathsMap()
        }

        assertEquals(1, selectCount)
        assertEquals(1, countWordsSelectQueries())
        assertEquals(
            mapOf(
                p1 to setOf("a.jpg", " untrimmed.jpg "),
                p2 to setOf("a.jpg", "b.png")
            ),
            map
        )
        assertFalse(map.containsKey(p3))
    }

    @Test
    fun `computeCorpusStorageReport and cleanTempAndOrphanFiles batch image queries across 12 projects`() = runBlocking {
        val projectIds = ArrayList<Long>(12)
        val extRoot = app.getExternalFilesDir(null)!!
        val createdDirs = ArrayList<File>()
        try {
            var expectedActiveBytes = 0L
            var expectedOrphanBytes = 0L
            var expectedOrphanCount = 0
            val expectedKeptFiles = ArrayList<File>()
            val expectedDeletedFiles = ArrayList<File>()

            for (i in 0 until 12) {
                val pid = db.projectDao().insertProject(Project(name = "StorageProj_$i"))
                projectIds.add(pid)
                val projDir = File(extRoot, "project_$pid").apply { mkdirs() }
                createdDirs.add(projDir)

                when {
                    i < 8 -> {
                        // Projects 0..7: images/ dir with referenced + duplicate + whitespace + orphan images
                        val refName = "ref_$i.jpg"
                        val spacedName = "img $i.png"
                        db.wordDao().insertWords(
                            listOf(
                                Word(projectId = pid, text = "词A", originalIndex = 0, imagePath = refName),
                                Word(projectId = pid, text = "词B", originalIndex = 1, imagePath = refName),
                                Word(projectId = pid, text = "词C", originalIndex = 2, imagePath = spacedName),
                                Word(projectId = pid, text = "词D", originalIndex = 3, imagePath = "   ")
                            )
                        )
                        val imagesDir = File(projDir, WordImageManager.IMAGES_SUBDIR).apply { mkdirs() }
                        val refFile = File(imagesDir, refName).apply { writeBytes(ByteArray(100 + i)) }
                        val spacedFile = File(imagesDir, spacedName).apply { writeBytes(ByteArray(50 + i)) }
                        val orphanFile = File(imagesDir, "orphan_$i.jpg").apply { writeBytes(ByteArray(200 + i)) }
                        expectedActiveBytes += refFile.length() + spacedFile.length()
                        expectedOrphanBytes += orphanFile.length()
                        expectedOrphanCount += 1
                        expectedKeptFiles.add(refFile)
                        expectedKeptFiles.add(spacedFile)
                        expectedDeletedFiles.add(orphanFile)
                    }
                    i == 8 -> {
                        // Project 8: images/ dir exists, but DB has NO non-blank referenced images
                        db.wordDao().insertWords(
                            listOf(
                                Word(projectId = pid, text = "空图1", originalIndex = 0, imagePath = ""),
                                Word(projectId = pid, text = "空图2", originalIndex = 1, imagePath = "   ")
                            )
                        )
                        val imagesDir = File(projDir, WordImageManager.IMAGES_SUBDIR).apply { mkdirs() }
                        val orphanOnly = File(imagesDir, "unreferenced_only.jpg").apply { writeBytes(ByteArray(333)) }
                        expectedOrphanBytes += orphanOnly.length()
                        expectedOrphanCount += 1
                        expectedDeletedFiles.add(orphanOnly)
                    }
                    else -> {
                        // Projects 9..11: no images/ directory on disk
                        db.wordDao().insertWords(
                            listOf(
                                Word(projectId = pid, text = "无图目录", originalIndex = 0, imagePath = "phantom_$i.jpg")
                            )
                        )
                    }
                }
            }

            val vm = RecordingViewModel(app, repo)
            val deadlineMs = System.currentTimeMillis() + 5_000L
            while (
                (vm.allProjects.value.size < 12 || vm.projectSummaries.value.size < 12) &&
                System.currentTimeMillis() < deadlineMs
            ) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(20L)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(12, vm.allProjects.value.size)
            assertEquals(12, vm.projectSummaries.value.size)

            // 1. computeCorpusStorageReport must issue at most 1 SELECT against `words`
            val (report, _) = countSelectQueries {
                vm.computeCorpusStorageReport()
            }
            val reportWordsQueries = countWordsSelectQueries()
            assertEquals(
                "Expected exactly 1 SELECT against words across 12 projects, got $reportWordsQueries",
                1,
                reportWordsQueries
            )
            assertEquals(expectedActiveBytes, report.activeBytes)
            assertEquals(expectedOrphanBytes, report.tempAndOrphanBytes)
            assertEquals(expectedOrphanCount, report.tempAndOrphanFileCount)
            assertEquals(333L, report.projectStats[projectIds[8]]?.orphanBytes)
            assertEquals(1, report.projectStats[projectIds[8]]?.orphanFileCount)

            // 2. cleanTempAndOrphanFiles must issue at most 1 SELECT against `words` and prune exact orphans
            val cleanupDone = CompletableDeferred<Pair<Long, Int>>()
            val (cleanupResult, _) = countSelectQueries {
                vm.cleanTempAndOrphanFiles { freed, count ->
                    cleanupDone.complete(freed to count)
                }
                val cleanDeadline = System.currentTimeMillis() + 10_000L
                while (!cleanupDone.isCompleted && System.currentTimeMillis() < cleanDeadline) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(20L)
                }
                withTimeout(1_000L) { cleanupDone.await() }
            }
            val cleanupWordsQueries = countWordsSelectQueries()
            assertEquals(
                "Expected exactly 1 SELECT against words during cleanup across 12 projects, got $cleanupWordsQueries",
                1,
                cleanupWordsQueries
            )
            assertEquals(expectedOrphanBytes, cleanupResult.first)
            assertEquals(expectedOrphanCount, cleanupResult.second)
            expectedKeptFiles.forEach { f ->
                assertTrue("Referenced image should be kept: ${f.path}", f.exists())
            }
            expectedDeletedFiles.forEach { f ->
                assertFalse("Orphan image should be deleted: ${f.path}", f.exists())
            }

            // 3. When NO project has an images/ directory, lazy loading must issue 0 `words` SELECT queries
            for (pid in projectIds) {
                File(File(extRoot, "project_$pid"), WordImageManager.IMAGES_SUBDIR).deleteRecursively()
            }
            val (noImgReport, _) = countSelectQueries {
                vm.computeCorpusStorageReport()
            }
            assertEquals(0, countWordsSelectQueries())
            assertEquals(0L, noImgReport.activeBytes)
            assertEquals(0L, noImgReport.tempAndOrphanBytes)
            assertEquals(0, noImgReport.tempAndOrphanFileCount)

            val noImgCleanDone = CompletableDeferred<Pair<Long, Int>>()
            val (noImgCleanResult, _) = countSelectQueries {
                vm.cleanTempAndOrphanFiles { freed, count ->
                    noImgCleanDone.complete(freed to count)
                }
                val cleanDeadline = System.currentTimeMillis() + 10_000L
                while (!noImgCleanDone.isCompleted && System.currentTimeMillis() < cleanDeadline) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(20L)
                }
                withTimeout(1_000L) { noImgCleanDone.await() }
            }
            assertEquals(0, countWordsSelectQueries())
            assertEquals(0L, noImgCleanResult.first)
            assertEquals(0, noImgCleanResult.second)
        } finally {
            createdDirs.forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun `benchmark compares per-project getWordsForProjectSync loop against getAllProjectImagePathsMap on 20 projects x 500 words`() = runBlocking {
        val projectCount = 20
        val wordsPerProject = 500
        val projectIds = ArrayList<Long>(projectCount)

        repo.runInTransaction {
            for (pIdx in 0 until projectCount) {
                val pid = db.projectDao().insertProject(Project(name = "BenchImgProj_$pIdx"))
                projectIds.add(pid)
                val words = (0 until wordsPerProject).map { wIdx ->
                    val img = when {
                        wIdx % 5 == 0 -> "p${pIdx}_img_${wIdx % 40}.jpg"
                        wIdx % 17 == 0 -> "   "
                        else -> ""
                    }
                    Word(
                        projectId = pid,
                        text = "词_${pIdx}_$wIdx",
                        originalIndex = wIdx,
                        remark = "remark_$wIdx",
                        groupName = "组${wIdx % 5}",
                        imagePath = img
                    )
                }
                db.wordDao().insertWords(words)
            }
        }

        val legacyStartNs = System.nanoTime()
        val (legacyMap, legacyQueries) = countSelectQueries {
            val map = HashMap<Long, Set<String>>()
            for (pid in projectIds) {
                val imgs = repo.getWordsForProjectSync(pid)
                    .mapNotNull { it.imagePath.takeIf { p -> p.isNotBlank() } }
                    .toHashSet()
                if (imgs.isNotEmpty()) {
                    map[pid] = imgs
                }
            }
            map
        }
        val legacyMs = (System.nanoTime() - legacyStartNs) / 1_000_000.0

        val batchStartNs = System.nanoTime()
        val (batchedMap, batchQueries) = countSelectQueries {
            repo.getAllProjectImagePathsMap()
        }
        val batchMs = (System.nanoTime() - batchStartNs) / 1_000_000.0

        println(
            "BENCHMARK (20 projects x 500 words imagePath): " +
                "legacy=${legacyQueries} queries (${String.format("%.1f", legacyMs)} ms), " +
                "batched=${batchQueries} query (${String.format("%.1f", batchMs)} ms)"
        )

        assertEquals(projectCount, legacyQueries)
        assertEquals(1, batchQueries)
        assertEquals(legacyMap, batchedMap)
    }

    private fun zipEntryCount(bytes: ByteArray): Int {
        var count = 0
        ZipInputStream(bytes.inputStream()).use { zis ->
            while (zis.nextEntry != null) {
                count++
                zis.closeEntry()
            }
        }
        return count
    }
}
