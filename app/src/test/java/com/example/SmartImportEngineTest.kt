package com.example

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppDatabase
import com.example.data.ProjectRepository
import com.example.utils.AudioWavNormalizer
import com.example.utils.ImportItemKind
import com.example.utils.ImportTargetMode
import com.example.utils.MergeAudioPolicy
import com.example.utils.PairingMatchKind
import com.example.utils.SmartImportEngine
import com.example.utils.SmartImportPlanConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SmartImportEngineTest {

    private fun writeStereoFloatWav(target: File, sampleRate: Int = 48000, durationMs: Int = 180) {
        target.parentFile?.mkdirs()
        val frames = (sampleRate * durationMs) / 1000
        val channels = 2
        val bytesPerSample = 4 // 32-bit IEEE float
        val blockAlign = channels * bytesPerSample
        val dataSize = frames * blockAlign
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(3) // WAVE_FORMAT_IEEE_FLOAT
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * blockAlign)
        buf.putShort(blockAlign.toShort())
        buf.putShort(32)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataSize)
        for (i in 0 until frames) {
            val s = (0.45 * sin(2.0 * PI * 220.0 * i / sampleRate)).toFloat()
            buf.putFloat(s)
            buf.putFloat(s * 0.8f)
        }
        target.writeBytes(buf.array())
    }

    private fun writeCanonicalMono16Wav(target: File, sampleRate: Int = 44100, durationMs: Int = 160) {
        target.parentFile?.mkdirs()
        val frames = (sampleRate * durationMs) / 1000
        val dataSize = frames * 2
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(1) // Mono
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 2)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataSize)
        for (i in 0 until frames) {
            val s = (12000.0 * sin(2.0 * PI * 240.0 * i / sampleRate)).toInt().toShort()
            buf.putShort(s)
        }
        target.writeBytes(buf.array())
    }

    @Test
    fun `audioWavNormalizer converts stereo 32bit float wav into canonical 44byte mono 16bit pcm`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val tmpDir = File(app.cacheDir, "wav_norm_test_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val floatWav = File(tmpDir, "stereo_float.wav")
            val outWav = File(tmpDir, "canonical_out.wav")
            writeStereoFloatWav(floatWav, sampleRate = 48000, durationMs = 200)

            val rawInfo = AudioWavNormalizer.inspectWavHeader(floatWav)
            assertNotNull(rawInfo)
            assertEquals(false, rawInfo!!.isCanonicalMono16Pcm)
            assertEquals(2, rawInfo.channels)
            assertEquals(32, rawInfo.bitsPerSample)

            val ok = AudioWavNormalizer.tryNormalizeRiffOrAiffToMono16Wav(floatWav, outWav)
            assertTrue(ok)
            val normInfo = AudioWavNormalizer.inspectWavHeader(outWav)
            assertNotNull(normInfo)
            assertTrue(normInfo!!.isCanonicalMono16Pcm)
            assertEquals(1, normInfo.channels)
            assertEquals(16, normInfo.bitsPerSample)
            assertEquals(48000, normInfo.sampleRate)
            assertTrue(normInfo.durationMs in 190L..210L)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `smartImportEngine pairs simultaneous wordlist and multi take audio and executes create and merge`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val sessionDir = SmartImportEngine.createSessionStagingDir(app)
        val sourceDir = File(app.cacheDir, "smart_src_${System.currentTimeMillis()}").apply { mkdirs() }
        val createdProjectIds = mutableListOf<Long>()
        try {
            val repo = ProjectRepository(db)
            val spkZhangId = repo.createSpeaker("张三", "男", 54, "苏州", "", "")
            val spkLiId = repo.createSpeaker("李阿姨", "女", 61, "苏州", "", "")

            // Prepare mixed CSV wordlist + multi-format/multi-take WAV files in sourceDir
            val csvFile = File(sourceDir, "吴语声母字表.csv")
            csvFile.writeText("序号,分组,词条,提示\n1,唇音,坡,pʰu\n2,唇音,拍,pʰaʔ\n3,舌尖音,搭,taʔ\n", Charsets.UTF_8)

            val wavExact = File(sourceDir, "001_坡.wav").also { writeCanonicalMono16Wav(it) }
            val wavWord = File(sourceDir, "拍.wav").also { writeStereoFloatWav(it) }
            val wavIndex = File(sourceDir, "03.wav").also { writeCanonicalMono16Wav(it) }
            val wavAuto1 = File(sourceDir, "街_1.wav").also { writeCanonicalMono16Wav(it) }
            val wavAuto2 = File(sourceDir, "街_2.wav").also { writeCanonicalMono16Wav(it) }
            val spkSubDir = File(sourceDir, "李阿姨").apply { mkdirs() }
            val wavSubSpk = File(spkSubDir, "001_坡.wav").also { writeCanonicalMono16Wav(it) }

            // Stage via plain zip bundle (contains folder hierarchy + csv + audio) AND standalone files
            val plainBundleZip = File(sourceDir, "采集素材包.zip")
            ByteArrayOutputStream().also { bos ->
                ZipOutputStream(bos).use { zos ->
                    fun addEntry(entryPath: String, file: File) {
                        zos.putNextEntry(ZipEntry(entryPath))
                        zos.write(file.readBytes())
                        zos.closeEntry()
                    }
                    addEntry("吴语声母字表.csv", csvFile)
                    addEntry("001_坡.wav", wavExact)
                    addEntry("拍.wav", wavWord)
                    addEntry("03.wav", wavIndex)
                    addEntry("街_1.wav", wavAuto1)
                    addEntry("街_2.wav", wavAuto2)
                    addEntry("李阿姨/001_坡.wav", wavSubSpk)
                }
                plainBundleZip.writeBytes(bos.toByteArray())
            }

            val staged = SmartImportEngine.stageUrisIntoPool(
                context = app,
                sessionDir = sessionDir,
                existingStaged = emptyList(),
                uris = listOf(Uri.fromFile(plainBundleZip))
            )

            // Verify plain ZIP bundle unpacked into 1 WORDLIST_DOC + 6 AUDIO_CLIP items (not treated as opaque archive)
            assertEquals(1, staged.count { it.kind == ImportItemKind.WORDLIST_DOC })
            assertEquals(6, staged.count { it.kind == ImportItemKind.AUDIO_CLIP })

            val allSpeakers = db.speakerDao().getAllSpeakers().first()
            val config = SmartImportPlanConfig(
                targetMode = ImportTargetMode.CREATE_NEW_PROJECT,
                defaultSpeakerName = "张三",
                autoDetectSubfolderSpeakers = true,
                autoCreateWordsForUnmatchedAudio = true
            )
            val plan = SmartImportEngine.buildImportPlan(
                stagedItems = staged,
                existingWordsInMergeTarget = emptyList(),
                knownSpeakers = allSpeakers,
                config = config
            )

            assertEquals(4, plan.candidateWords.size) // 坡, 拍, 搭 + auto-created 街
            assertEquals(1, plan.autoCreatedWordCount)
            assertEquals(6, plan.readyAudioCount)

            val byDisplay = plan.audioPairings.associateBy { "${it.audioItem.relativeFolder}/${it.audioItem.displayName}".trimStart('/') }
            assertEquals(PairingMatchKind.EXACT_INDEX_AND_WORD, byDisplay.getValue("001_坡.wav").matchKind)
            assertEquals(PairingMatchKind.WORD_TEXT, byDisplay.getValue("拍.wav").matchKind)
            assertEquals(PairingMatchKind.INDEX_ONLY, byDisplay.getValue("03.wav").matchKind)
            assertEquals(PairingMatchKind.AUTO_NEW_WORD, byDisplay.getValue("街_1.wav").matchKind)
            assertEquals(2, byDisplay.getValue("街_2.wav").totalTakesForTarget)
            assertEquals("李阿姨", byDisplay.getValue("李阿姨/001_坡.wav").resolvedSpeakerName)

            // Execute Create New Project
            val result = SmartImportEngine.executeImportPlan(
                context = app,
                repository = repo,
                plan = plan,
                config = config,
                existingProjects = emptyList(),
                existingSpeakers = allSpeakers,
                defaultSpeakerId = spkZhangId
            )
            assertTrue(result.summaryMessage, result.success)
            assertNotNull(result.primaryProjectId)
            val createdProjId = result.primaryProjectId!!
            createdProjectIds.add(createdProjId)
            assertEquals(4, result.createdOrAddedWordCount)
            assertEquals(6, result.importedAudioCount)

            // Verify Zhang San has 4 recorded words (with 2 takes on 街), and Li Ayi has 1 recorded word (坡)
            val zhangWords = repo.getWordsForProjectWithSpeakerSync(createdProjId, spkZhangId)
            assertEquals(4, zhangWords.count { it.isRecorded })
            val jieWord = zhangWords.first { it.text == "街" }
            val projAudioDir = File(app.getExternalFilesDir(null), "project_$createdProjId")
            val jieTakeFiles = projAudioDir.listFiles()?.filter {
                it.name.startsWith("word_${jieWord.id}_speaker_${spkZhangId}_") && it.name.endsWith(".wav")
            }.orEmpty()
            assertEquals(2, jieTakeFiles.size)

            val liWords = repo.getWordsForProjectWithSpeakerSync(createdProjId, spkLiId)
            assertEquals(1, liWords.count { it.isRecorded })
            assertEquals("坡", liWords.first { it.isRecorded }.text)

            // Test Merge into Existing Project with ONLY_FILL_UNRECORDED + 1 new word
            val mergeSession = SmartImportEngine.createSessionStagingDir(app)
            try {
                val mergeAudioExisting = File(sourceDir, "001_坡_补.wav").also { writeCanonicalMono16Wav(it) }
                val mergeAudioNew = File(sourceDir, "飞.wav").also { writeCanonicalMono16Wav(it) }
                val mergeStaged = SmartImportEngine.stageUrisIntoPool(
                    context = app,
                    sessionDir = mergeSession,
                    existingStaged = emptyList(),
                    uris = listOf(Uri.fromFile(mergeAudioExisting), Uri.fromFile(mergeAudioNew))
                )
                val existingWords = repo.getWordsForProjectSync(createdProjId)
                val mergeConfig = SmartImportPlanConfig(
                    targetMode = ImportTargetMode.MERGE_EXISTING_PROJECT,
                    mergeTargetProjectId = createdProjId,
                    defaultSpeakerName = "张三",
                    mergeAudioPolicy = MergeAudioPolicy.ONLY_FILL_UNRECORDED,
                    autoCreateWordsForUnmatchedAudio = true
                )
                val mergePlan = SmartImportEngine.buildImportPlan(
                    stagedItems = mergeStaged,
                    existingWordsInMergeTarget = existingWords,
                    knownSpeakers = db.speakerDao().getAllSpeakers().first(),
                    config = mergeConfig
                )
                val mergeRes = SmartImportEngine.executeImportPlan(
                    context = app,
                    repository = repo,
                    plan = mergePlan,
                    config = mergeConfig,
                    existingProjects = db.projectDao().getAllProjects().first(),
                    existingSpeakers = db.speakerDao().getAllSpeakers().first(),
                    defaultSpeakerId = spkZhangId
                )
                assertTrue(mergeRes.summaryMessage, mergeRes.success)
                assertEquals(1, mergeRes.createdOrAddedWordCount) // "飞" added
                assertEquals(1, mergeRes.importedAudioCount) // "001_坡" skipped due to ONLY_FILL_UNRECORDED, "飞" imported!
            } finally {
                SmartImportEngine.cleanupSessionStagingDir(mergeSession)
            }
        } finally {
            createdProjectIds.forEach { pid ->
                File(app.getExternalFilesDir(null), "project_$pid").deleteRecursively()
            }
            SmartImportEngine.cleanupSessionStagingDir(sessionDir)
            sourceDir.deleteRecursively()
            db.close()
        }
    }

    private fun writeTinyPng(target: File) {
        target.parentFile?.mkdirs()
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        target.outputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bmp.recycle()
    }

    private fun writeSimpleTextGrid(target: File, label: String) {
        target.parentFile?.mkdirs()
        target.writeText(
            """
            File type = "ooTextFile"
            Object class = "TextGrid"

            xmin = 0
            xmax = 0.16
            tiers? <exists>
            size = 1
            item []:
                item [1]:
                    class = "IntervalTier"
                    name = "word"
                    xmin = 0
                    xmax = 0.16
                    intervals: size = 1
                    intervals [1]:
                        xmin = 0
                        xmax = 0.16
                        text = "$label"
            """.trimIndent() + "\n",
            Charsets.UTF_8
        )
    }

    @Test
    fun `smartImportEngine merge executes constant SQLite queries across updated words new words recordings and textgrids`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val capturedSql = Collections.synchronizedList(mutableListOf<String>())
        val recordingSql = AtomicBoolean(false)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCallback(
                RoomDatabase.QueryCallback { sqlQuery, _ ->
                    if (recordingSql.get()) {
                        capturedSql.add(sqlQuery.replace(Regex("\\s+"), " ").trim())
                    }
                },
                Executor { it.run() }
            )
            .build()

        val sourceDir = File(app.cacheDir, "smart_batch_merge_src_${System.currentTimeMillis()}").apply { mkdirs() }
        val createdProjectIds = mutableListOf<Long>()

        suspend fun runBatchMergeScenario(
            batchLabel: String,
            itemCount: Int,
            mergeAudioPolicy: MergeAudioPolicy
        ): List<String> {
            val repo = ProjectRepository(db)
            val spkDefaultId = repo.createSpeaker("主发_$batchLabel", "男", 40, "官话", "", "")
            val spkOtherId = repo.createSpeaker("副发_$batchLabel", "女", 38, "官话", "", "")

            // Use clean CJK+letter word names (no underscores or trailing digits that parseAudioTokens treats as take suffixes)
            fun makeWordName(prefix: String, idx: Int): String {
                val c1 = ('A' + (idx / 26))
                val c2 = ('A' + (idx % 26))
                return "$prefix$c1$c2"
            }

            // Existing words:
            //   0 until itemCount       -> will have updated prompt images + existing recordings (for default speaker)
            //   itemCount until 2*item  -> will have existing recordings for spkOtherId only (for TextGrid fallback pairing)
            val existingNames = (0 until itemCount * 2).map { idx -> makeWordName("旧词", idx) }
            val newNames = (0 until itemCount).map { idx -> makeWordName("新词", idx) }
            val projectId = repo.createProject(
                name = "目标项目_$batchLabel",
                description = "",
                wordTexts = existingNames,
                speakerId = spkDefaultId,
                enablePicturePrompts = false
            )
            createdProjectIds.add(projectId)
            val existingWords = repo.getWordsForProjectSync(projectId)
            val projDir = File(app.getExternalFilesDir(null), "project_$projectId").apply { mkdirs() }

            // Seed existing recordings:
            // - First half recorded by spkDefaultId using a custom filename (to verify custom-recording backup on overwrite)
            // - Second half recorded by spkOtherId only (to verify TextGrid pairing via preloaded project recordings)
            for (i in 0 until itemCount) {
                val w = existingWords[i]
                val customName = "custom_${batchLabel}_${i}.wav"
                writeCanonicalMono16Wav(File(projDir, customName))
                repo.saveSpeakerRecording(w.id, spkDefaultId, customName, 160L, "正常", 1000f, 12000)
            }
            for (i in itemCount until itemCount * 2) {
                val w = existingWords[i]
                val otherName = "word_${w.id}_speaker_${spkOtherId}_1000.wav"
                writeCanonicalMono16Wav(File(projDir, otherName))
                repo.saveSpeakerRecording(w.id, spkOtherId, otherName, 160L, "正常", 1000f, 12000)
            }

            val mergeSession = SmartImportEngine.createSessionStagingDir(app)
            val batchDir = File(sourceDir, batchLabel).apply { mkdirs() }
            try {
                val uris = mutableListOf<Uri>()

                // 1. Wordlist CSV containing existing words (matching empty remark) + itemCount brand-new words
                val csvLines = StringBuilder("序号,分组,词条,提示\n")
                for (i in 0 until itemCount * 2) {
                    csvLines.append("${i + 1},,${existingNames[i]},\n")
                }
                for (i in 0 until itemCount) {
                    csvLines.append("${itemCount * 2 + i + 1},新组,${newNames[i]},new_hint_$i\n")
                }
                val csvFile = File(batchDir, "merge_$batchLabel.csv").apply {
                    writeText(csvLines.toString(), Charsets.UTF_8)
                }
                uris.add(Uri.fromFile(csvFile))

                // 2. Updated prompt images for the first itemCount existing words
                for (i in 0 until itemCount) {
                    val img = File(batchDir, "${existingNames[i]}.png").also { writeTinyPng(it) }
                    uris.add(Uri.fromFile(img))
                }

                // 3. Audio for first itemCount existing words (hits existing recording policy)
                //    + Audio for itemCount new words (newly inserted recordings)
                for (i in 0 until itemCount) {
                    val wavExisting = File(batchDir, "${existingNames[i]}.wav").also { writeCanonicalMono16Wav(it) }
                    uris.add(Uri.fromFile(wavExisting))
                }
                for (i in 0 until itemCount) {
                    val wavNew = File(batchDir, "${newNames[i]}.wav").also { writeCanonicalMono16Wav(it) }
                    uris.add(Uri.fromFile(wavNew))
                }

                // 4. TextGrids:
                //    - paired with existing recordings of spkDefaultId
                //    - paired with existing recordings of spkOtherId (no speaker hint -> exercises project-wide fallback)
                //    - paired with newly imported audio for new words
                for (i in 0 until itemCount) {
                    val tgExisting = File(batchDir, "${existingNames[i]}.TextGrid")
                        .also { writeSimpleTextGrid(it, "existing_$i") }
                    uris.add(Uri.fromFile(tgExisting))
                }
                for (i in itemCount until itemCount * 2) {
                    val tgOther = File(batchDir, "${existingNames[i]}.TextGrid")
                        .also { writeSimpleTextGrid(it, "other_$i") }
                    uris.add(Uri.fromFile(tgOther))
                }
                for (i in 0 until itemCount) {
                    val tgNew = File(batchDir, "${newNames[i]}.TextGrid")
                        .also { writeSimpleTextGrid(it, "new_$i") }
                    uris.add(Uri.fromFile(tgNew))
                }

                val staged = SmartImportEngine.stageUrisIntoPool(
                    context = app,
                    sessionDir = mergeSession,
                    existingStaged = emptyList(),
                    uris = uris
                )
                val allSpeakers = db.speakerDao().getAllSpeakers().first()
                val allProjects = db.projectDao().getAllProjects().first()
                val config = SmartImportPlanConfig(
                    targetMode = ImportTargetMode.MERGE_EXISTING_PROJECT,
                    mergeTargetProjectId = projectId,
                    defaultSpeakerName = "主发_$batchLabel",
                    mergeAudioPolicy = mergeAudioPolicy,
                    autoCreateWordsForUnmatchedAudio = true
                )
                val plan = SmartImportEngine.buildImportPlan(
                    stagedItems = staged,
                    existingWordsInMergeTarget = existingWords,
                    knownSpeakers = allSpeakers,
                    config = config
                )

                capturedSql.clear()
                recordingSql.set(true)
                val result = try {
                    SmartImportEngine.executeImportPlan(
                        context = app,
                        repository = repo,
                        plan = plan,
                        config = config,
                        existingProjects = allProjects,
                        existingSpeakers = allSpeakers,
                        defaultSpeakerId = spkDefaultId
                    )
                } finally {
                    recordingSql.set(false)
                }

                assertTrue(result.summaryMessage, result.success)
                assertEquals(itemCount, result.createdOrAddedWordCount)
                val expectedImportedAudio = if (mergeAudioPolicy == MergeAudioPolicy.ONLY_FILL_UNRECORDED) {
                    itemCount
                } else {
                    itemCount * 2
                }
                assertEquals(expectedImportedAudio, result.importedAudioCount)
                assertEquals(itemCount * 3, result.importedTextGridCount)

                // Verify sequential originalIndex ordering and updated prompt images
                val wordsAfter = repo.getWordsForProjectSync(projectId)
                assertEquals(itemCount * 3, wordsAfter.size)
                assertEquals((0 until itemCount * 3).toList(), wordsAfter.map { it.originalIndex })
                for (i in 0 until itemCount) {
                    assertTrue(
                        "Expected updated prompt image on existing word $i",
                        wordsAfter[i].imagePath.isNotBlank()
                    )
                }
                val updatedProject = db.projectDao().getProjectById(projectId)
                assertNotNull(updatedProject)
                assertTrue(updatedProject!!.enablePicturePrompts)

                // Verify recordings & sidecar TextGrid files
                val recsAfter = repo.getRecordingsForProject(projectId)
                assertEquals(itemCount * 3, recsAfter.size)
                for (rec in recsAfter) {
                    val stem = rec.recordingFile.substringBeforeLast('.')
                    val tgSidecar = File(projDir, "$stem.TextGrid")
                    assertTrue("Expected sidecar TextGrid for ${rec.recordingFile}", tgSidecar.isFile && tgSidecar.length() > 0L)
                }

                // Verify custom-named recording backup was preserved on SAVE_AS_NEW_TAKE policy
                if (mergeAudioPolicy == MergeAudioPolicy.SAVE_AS_NEW_TAKE) {
                    for (i in 0 until itemCount) {
                        val w = wordsAfter[i]
                        val backupFiles = projDir.listFiles()?.filter {
                            it.name.startsWith("word_${w.id}_speaker_${spkDefaultId}_") && it.name.endsWith(".wav")
                        }.orEmpty()
                        assertTrue("Expected backup + new take for word ${w.id}", backupFiles.size >= 2)
                    }
                } else {
                    // ONLY_FILL_UNRECORDED must keep original custom filename untouched
                    for (i in 0 until itemCount) {
                        val w = wordsAfter[i]
                        val rec = repo.getSpeakerRecording(w.id, spkDefaultId)
                        assertEquals("custom_${batchLabel}_${i}.wav", rec?.recordingFile)
                    }
                }

                return capturedSql.toList()
            } finally {
                SmartImportEngine.cleanupSessionStagingDir(mergeSession)
            }
        }

        try {
            val smallSql = runBatchMergeScenario(
                batchLabel = "small",
                itemCount = 3,
                mergeAudioPolicy = MergeAudioPolicy.ONLY_FILL_UNRECORDED
            )
            val largerSql = runBatchMergeScenario(
                batchLabel = "large",
                itemCount = 10,
                mergeAudioPolicy = MergeAudioPolicy.SAVE_AS_NEW_TAKE
            )

            fun assertNoPerItemSelects(sqlLog: List<String>, label: String) {
                val lowerLog = sqlLog.map { it.lowercase(Locale.ROOT) }
                val perItemWordSelects = lowerLog.count {
                    it.startsWith("select ") && it.contains("from words") && it.contains("where id =")
                }
                val maxIndexSelects = lowerLog.count {
                    it.startsWith("select ") && it.contains("max(originalindex)")
                }
                val perPairRecSelects = lowerLog.count {
                    it.startsWith("select ") && it.contains("from speaker_recordings") &&
                        it.contains("wordid =") && it.contains("speakerid =")
                }
                val perWordRecSelects = lowerLog.count {
                    it.startsWith("select ") && it.contains("from speaker_recordings") &&
                        it.contains("where wordid =") && !it.contains("speakerid =")
                }
                assertEquals("[$label] getWordById must not be called during merge", 0, perItemWordSelects)
                assertEquals("[$label] getMaxOriginalIndex must not be called during merge", 0, maxIndexSelects)
                assertEquals("[$label] getSpeakerRecording must not be called during merge", 0, perPairRecSelects)
                assertEquals("[$label] getRecordingsForWord must not be called during merge", 0, perWordRecSelects)

                val projectWordPreloads = lowerLog.count {
                    it.startsWith("select ") && it.contains("from words") && it.contains("where projectid =")
                }
                val projectRecPreloads = lowerLog.count {
                    it.startsWith("select ") && it.contains("from speaker_recordings") && it.contains("where w.projectid =")
                }
                assertEquals("[$label] Expected exactly 2 project word reads (preload + ID resolve)", 2, projectWordPreloads)
                assertEquals("[$label] Expected exactly 1 project recording preload", 1, projectRecPreloads)
            }

            assertNoPerItemSelects(smallSql, "small")
            assertNoPerItemSelects(largerSql, "large")

            fun appSelects(sqlLog: List<String>): List<String> = sqlLog.filter { raw ->
                val lower = raw.lowercase(Locale.ROOT)
                lower.startsWith("select ") &&
                    lower != "select changes()" &&
                    !lower.contains("room_table_modification_log")
            }

            val smallSelects = appSelects(smallSql)
            val largerSelects = appSelects(largerSql)
            assertEquals(
                "Total application SELECT query count must remain constant regardless of merge batch size.\nsmall=$smallSelects\nlarge=$largerSelects",
                smallSelects.size,
                largerSelects.size
            )
            assertEquals("Unexpected application SELECTs: $smallSelects", 3, smallSelects.size)
        } finally {
            createdProjectIds.forEach { pid ->
                File(app.getExternalFilesDir(null), "project_$pid").deleteRecursively()
            }
            sourceDir.deleteRecursively()
            db.close()
        }
    }
}
