package com.example.data

import android.content.Context
import com.example.audio.SpeechQualityEvaluator
import com.example.utils.WordImageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.sin
import kotlin.system.measureNanoTime

class DesktopTransactionDiskIoSplitTest {

    private class TestDesktopContext(private val rootDir: File) : Context() {
        override val cacheDir: File
            get() = File(rootDir, "cache").apply { mkdirs() }

        override val filesDir: File
            get() = File(rootDir, "files").apply { mkdirs() }

        override fun getExternalFilesDir(type: String?): File {
            val base = File(rootDir, "files").apply { mkdirs() }
            return if (type.isNullOrEmpty()) base else File(base, type).apply { mkdirs() }
        }
    }

    private class InstrumentingAppDatabase(
        private val delegate: AppDatabase
    ) : AppDatabase() {
        val txCount = AtomicInteger(0)
        val totalTxHoldNanos = AtomicLong(0L)
        val maxTxHoldNanos = AtomicLong(0L)
        val txDurationsNanos = CopyOnWriteArrayList<Long>()

        val failNextInsertWords = AtomicBoolean(false)
        val failNextInsertRecording = AtomicBoolean(false)

        @Volatile
        var onTxEnter: ((Int) -> Unit)? = null

        @Volatile
        var onTxExit: ((Int) -> Unit)? = null

        private val wrappedWordDao = object : WordDao by delegate.wordDao() {
            override suspend fun insertWords(words: List<Word>) {
                if (failNextInsertWords.compareAndSet(true, false)) {
                    throw IllegalStateException("Injected wordDao.insertWords failure")
                }
                delegate.wordDao().insertWords(words)
            }
        }

        private val wrappedRecordingDao = object : SpeakerRecordingDao by delegate.speakerRecordingDao() {
            override suspend fun insertRecording(recording: SpeakerRecording): Long {
                if (failNextInsertRecording.compareAndSet(true, false)) {
                    throw IllegalStateException("Injected speakerRecordingDao.insertRecording failure")
                }
                return delegate.speakerRecordingDao().insertRecording(recording)
            }
        }

        fun resetStats() {
            txCount.set(0)
            totalTxHoldNanos.set(0L)
            maxTxHoldNanos.set(0L)
            txDurationsNanos.clear()
        }

        override fun projectDao(): ProjectDao = delegate.projectDao()
        override fun wordDao(): WordDao = wrappedWordDao
        override fun speakerDao(): SpeakerDao = delegate.speakerDao()
        override fun speakerRecordingDao(): SpeakerRecordingDao = wrappedRecordingDao
        override fun speakerWordNoteDao(): SpeakerWordNoteDao = delegate.speakerWordNoteDao()

        override suspend fun <R> withTransaction(block: suspend () -> R): R {
            val seq = txCount.incrementAndGet()
            var elapsedNs = 0L
            return delegate.withTransaction {
                val startNs = System.nanoTime()
                onTxEnter?.invoke(seq)
                try {
                    block()
                } finally {
                    onTxExit?.invoke(seq)
                    elapsedNs = System.nanoTime() - startNs
                    totalTxHoldNanos.addAndGet(elapsedNs)
                    txDurationsNanos.add(elapsedNs)
                    while (true) {
                        val prev = maxTxHoldNanos.get()
                        if (elapsedNs <= prev || maxTxHoldNanos.compareAndSet(prev, elapsedNs)) break
                    }
                }
            }
        }

        override fun close() {
            delegate.close()
        }
    }

    private fun buildMono16WavBytes(sampleRate: Int = 44100, durationMs: Int = 6000, freqHz: Double = 220.0): ByteArray {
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

    private fun stageDummyImages(context: Context, count: Int, payloadBytes: Int): List<ParsedWord> {
        val stagingDir = WordImageManager.getDraftStagingDir(context)
        val payload = ByteArray(payloadBytes) { i -> ((i * 31) and 0xFF).toByte() }
        return (0 until count).map { idx ->
            val fileName = "bench_img_%03d.jpg".format(Locale.US, idx)
            File(stagingDir, fileName).writeBytes(payload)
            ParsedWord(
                text = "图词$idx",
                remark = "备注$idx",
                groupName = "图片组",
                imagePath = "${WordImageManager.STAGED_PREFIX}$fileName"
            )
        }
    }

    private fun snapshotDirectoryState(dir: File): Map<String, Long> {
        if (!dir.exists()) return emptyMap()
        return dir.walkTopDown()
            .filter { it.isFile }
            .associate { it.relativeTo(dir).path to it.length() }
    }

    @Test
    fun `benchmark 200-image project import before vs after measures transaction lock hold time and concurrent writer wait latency`() = runBlocking {
        val tempDir = Files.createTempDirectory("phonacq_200img_bench").toFile()
        val baselineCtx = TestDesktopContext(File(tempDir, "baseline_env"))
        val afterCtx = TestDesktopContext(File(tempDir, "after_env"))
        val baselineDb = InstrumentingAppDatabase(AppDatabase.createForTest(File(tempDir, "baseline.db")))
        val afterDb = InstrumentingAppDatabase(AppDatabase.createForTest(File(tempDir, "after.db")))
        try {
            val imageCount = 200
            val imageSizeBytes = 128 * 1024 // 128 KB per image (~25.6 MB total)

            // --- BEFORE (Baseline): in-transaction image copies ---
            val baseRepo = ProjectRepository(baselineDb)
            val baseSpkId = baseRepo.createSpeaker("基准发音人", "女", 30, "上海", "", "")
            val baseOtherProjId = baseRepo.createProject("并发写入目标", "", listOf("词A"), baseSpkId)
            val baseOtherWordId = baseRepo.getWordsForProjectSync(baseOtherProjId).first().id
            val baseParsedWords = stageDummyImages(baselineCtx, imageCount, imageSizeBytes)
            baselineDb.resetStats()

            val baseWriterWaitsNs = CopyOnWriteArrayList<Long>()
            val baseWriterErrors = CopyOnWriteArrayList<Throwable>()
            val baseRunning = AtomicBoolean(true)
            val baseWriterJob = launch(Dispatchers.Default) {
                var iter = 0
                while (baseRunning.get()) {
                    try {
                        val waitNs = measureNanoTime {
                            baselineDb.withTransaction {
                                baselineDb.speakerWordNoteDao().upsertNote(
                                    SpeakerWordNote(
                                        wordId = baseOtherWordId,
                                        speakerId = baseSpkId,
                                        note = "base_$iter",
                                        updatedAt = iter.toLong()
                                    )
                                )
                            }
                        }
                        baseWriterWaitsNs.add(waitNs)
                        iter++
                    } catch (t: Throwable) {
                        baseWriterErrors.add(t)
                    }
                    delay(1)
                }
            }
            delay(5)
            val baselineTotalNs = measureNanoTime {
                baselineDb.withTransaction {
                    val projectId = baselineDb.projectDao().insertProject(
                        Project(
                            name = "基准200图项目",
                            description = "",
                            speakerId = baseSpkId,
                            enablePicturePrompts = true
                        )
                    )
                    val words = baseParsedWords.mapIndexed { index, parsed ->
                        val committedImg = WordImageManager.commitImageToProjectSync(
                            baselineCtx,
                            projectId,
                            parsed.imagePath
                        )
                        Word(
                            projectId = projectId,
                            text = parsed.text,
                            originalIndex = index,
                            remark = parsed.remark,
                            groupName = parsed.groupName,
                            imagePath = committedImg
                        )
                    }
                    baselineDb.wordDao().insertWords(words)
                }
            }
            baseRunning.set(false)
            baseWriterJob.join()
            val baselineMaxTxHoldMs = baselineDb.maxTxHoldNanos.get() / 1_000_000.0
            val baselineTotalTxHoldMs = baselineDb.totalTxHoldNanos.get() / 1_000_000.0
            val baselineMaxWriterWaitMs = (baseWriterWaitsNs.maxOrNull() ?: 0L) / 1_000_000.0

            // --- AFTER (Refactored): split transactions around disk I/O ---
            val afterRepo = ProjectRepository(afterDb)
            val afterSpkId = afterRepo.createSpeaker("优化发音人", "女", 30, "上海", "", "")
            val afterOtherProjId = afterRepo.createProject("并发写入目标", "", listOf("词A"), afterSpkId)
            val afterOtherWordId = afterRepo.getWordsForProjectSync(afterOtherProjId).first().id
            val afterParsedWords = stageDummyImages(afterCtx, imageCount, imageSizeBytes)
            afterDb.resetStats()

            val afterWriterWaitsNs = CopyOnWriteArrayList<Long>()
            val afterWriterErrors = CopyOnWriteArrayList<Throwable>()
            val afterRunning = AtomicBoolean(true)
            val afterWriterJob = launch(Dispatchers.Default) {
                var iter = 0
                while (afterRunning.get()) {
                    try {
                        val waitNs = measureNanoTime {
                            afterDb.withTransaction {
                                afterDb.speakerWordNoteDao().upsertNote(
                                    SpeakerWordNote(
                                        wordId = afterOtherWordId,
                                        speakerId = afterSpkId,
                                        note = "after_$iter",
                                        updatedAt = iter.toLong()
                                    )
                                )
                            }
                        }
                        afterWriterWaitsNs.add(waitNs)
                        iter++
                    } catch (t: Throwable) {
                        afterWriterErrors.add(t)
                    }
                    delay(1)
                }
            }
            delay(5)
            var createdProjectId = -1L
            val afterTotalNs = measureNanoTime {
                createdProjectId = afterRepo.createProjectWithParsedWords(
                    name = "优化200图项目",
                    description = "desc",
                    parsedWords = afterParsedWords,
                    speakerId = afterSpkId,
                    enablePicturePrompts = true,
                    context = afterCtx
                )
            }
            afterRunning.set(false)
            afterWriterJob.join()

            val afterMaxTxHoldMs = afterDb.maxTxHoldNanos.get() / 1_000_000.0
            val afterTotalTxHoldMs = afterDb.totalTxHoldNanos.get() / 1_000_000.0
            val afterMaxWriterWaitMs = (afterWriterWaitsNs.maxOrNull() ?: 0L) / 1_000_000.0

            println(
                String.format(
                    Locale.US,
                    "DESKTOP_JDBC_200_IMAGE_BENCHMARK: " +
                        "baselineTotalMs=%.2f, baselineMaxTxHoldMs=%.2f, baselineMaxWriterWaitMs=%.2f, baselineWriterOps=%d | " +
                        "afterTotalMs=%.2f, afterMaxTxHoldMs=%.2f, afterTotalTxHoldMs=%.2f, afterMaxWriterWaitMs=%.2f, afterWriterOps=%d",
                    baselineTotalNs / 1_000_000.0,
                    baselineMaxTxHoldMs,
                    baselineMaxWriterWaitMs,
                    baseWriterWaitsNs.size,
                    afterTotalNs / 1_000_000.0,
                    afterMaxTxHoldMs,
                    afterTotalTxHoldMs,
                    afterMaxWriterWaitMs,
                    afterWriterWaitsNs.size
                )
            )

            assertTrue("Concurrent writer had errors: $afterWriterErrors", afterWriterErrors.isEmpty())
            assertTrue("Concurrent writer should complete writes during 200-image import", afterWriterWaitsNs.isNotEmpty())
            assertEquals(imageCount, afterRepo.getWordsForProjectSync(createdProjectId).size)
            val destImgDir = WordImageManager.getProjectImagesDir(afterCtx, createdProjectId)
            assertEquals(imageCount, destImgDir.listFiles()?.count { it.isFile } ?: 0)
            // Staged source files must be cleaned up after commit succeeds
            val remainingStaged = WordImageManager.getDraftStagingDir(afterCtx).listFiles()?.count { it.isFile } ?: 0
            assertEquals("Expected all staged images to be deleted after successful commit", 0, remainingStaged)

            assertTrue(
                "Expected afterMaxTxHoldMs ($afterMaxTxHoldMs) < baselineMaxTxHoldMs ($baselineMaxTxHoldMs)",
                afterMaxTxHoldMs < baselineMaxTxHoldMs
            )
            assertTrue(
                "Expected afterMaxWriterWaitMs ($afterMaxWriterWaitMs) < baselineMaxWriterWaitMs ($baselineMaxWriterWaitMs)",
                afterMaxWriterWaitMs < baselineMaxWriterWaitMs
            )
        } finally {
            baselineDb.close()
            afterDb.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `benchmark variant WAV clone before vs after measures transaction lock hold time and concurrent writer wait latency`() = runBlocking {
        val tempDir = Files.createTempDirectory("phonacq_variant_wav_bench").toFile()
        val baselineCtx = TestDesktopContext(File(tempDir, "baseline_env"))
        val afterCtx = TestDesktopContext(File(tempDir, "after_env"))
        val baselineDb = InstrumentingAppDatabase(AppDatabase.createForTest(File(tempDir, "baseline.db")))
        val afterDb = InstrumentingAppDatabase(AppDatabase.createForTest(File(tempDir, "after.db")))
        try {
            val wavBytes = buildMono16WavBytes(sampleRate = 48000, durationMs = 12000) // ~1.15 MB WAV

            // --- BEFORE (Baseline): copyTo + SpeechQualityEvaluator.evaluate inside withTransaction ---
            val baseRepo = ProjectRepository(baselineDb)
            val baseSpkId = baseRepo.createSpeaker("基准人", "男", 35, "北京", "", "")
            val baseProjId = baseRepo.createProject("变体基准", "", listOf("词1", "词2"), baseSpkId)
            val baseWords = baseRepo.getWordsForProjectSync(baseProjId).sortedBy { it.originalIndex }
            val baseSrcWav = File(tempDir, "base_src.wav").apply { writeBytes(wavBytes) }
            baselineDb.resetStats()

            val baseWriterWaitsNs = CopyOnWriteArrayList<Long>()
            val baseRunning = AtomicBoolean(true)
            val baseWriterJob = launch(Dispatchers.Default) {
                var iter = 0
                while (baseRunning.get()) {
                    val waitNs = measureNanoTime {
                        baselineDb.withTransaction {
                            baselineDb.speakerWordNoteDao().upsertNote(
                                SpeakerWordNote(
                                    wordId = baseWords[1].id,
                                    speakerId = baseSpkId,
                                    note = "bw_$iter",
                                    updatedAt = iter.toLong()
                                )
                            )
                        }
                    }
                    baseWriterWaitsNs.add(waitNs)
                    iter++
                    delay(1)
                }
            }
            delay(5)
            val baselineTotalNs = measureNanoTime {
                baselineDb.withTransaction {
                    baselineDb.wordDao().shiftOriginalIndicesAfter(baseProjId, baseWords[0].originalIndex)
                    val insertedId = baselineDb.wordDao().insertWord(
                        Word(
                            projectId = baseProjId,
                            text = "词1 (文读)",
                            originalIndex = baseWords[0].originalIndex + 1,
                            remark = "",
                            groupName = ""
                        )
                    )
                    val projDir = File(baselineCtx.getExternalFilesDir(null), "project_$baseProjId").apply { mkdirs() }
                    val destName = "word_${insertedId}_speaker_${baseSpkId}_${System.currentTimeMillis()}.wav"
                    val destFile = File(projDir, destName)
                    baseSrcWav.copyTo(destFile, overwrite = true)
                    val eval = SpeechQualityEvaluator.evaluate(destFile)
                    baseRepo.saveSpeakerRecording(
                        wordId = insertedId,
                        speakerId = baseSpkId,
                        recordingFile = destName,
                        durationMs = eval.totalDurationMs.toLong().coerceAtLeast(100L),
                        qualityStatus = "正常",
                        avgRms = eval.avgSpeechRms.coerceAtLeast(0f),
                        peakAmplitude = eval.peakAmplitude.coerceIn(0, 32767)
                    )
                }
            }
            baseRunning.set(false)
            baseWriterJob.join()
            val baselineMaxTxHoldMs = baselineDb.maxTxHoldNanos.get() / 1_000_000.0
            val baselineMaxWriterWaitMs = (baseWriterWaitsNs.maxOrNull() ?: 0L) / 1_000_000.0

            // --- AFTER (Refactored): insertVariantWordAfter ---
            val afterRepo = ProjectRepository(afterDb)
            val afterSpkId = afterRepo.createSpeaker("优化人", "男", 35, "北京", "", "")
            val afterProjId = afterRepo.createProject("变体优化", "", listOf("词1", "词2"), afterSpkId)
            val afterWords = afterRepo.getWordsForProjectSync(afterProjId).sortedBy { it.originalIndex }
            val afterSrcWav = File(tempDir, "after_src.wav").apply { writeBytes(wavBytes) }
            afterDb.resetStats()

            val afterWriterWaitsNs = CopyOnWriteArrayList<Long>()
            val afterWriterErrors = CopyOnWriteArrayList<Throwable>()
            val afterRunning = AtomicBoolean(true)
            val afterWriterJob = launch(Dispatchers.Default) {
                var iter = 0
                while (afterRunning.get()) {
                    try {
                        val waitNs = measureNanoTime {
                            afterDb.withTransaction {
                                afterDb.speakerWordNoteDao().upsertNote(
                                    SpeakerWordNote(
                                        wordId = afterWords[1].id,
                                        speakerId = afterSpkId,
                                        note = "aw_$iter",
                                        updatedAt = iter.toLong()
                                    )
                                )
                            }
                        }
                        afterWriterWaitsNs.add(waitNs)
                        iter++
                    } catch (t: Throwable) {
                        afterWriterErrors.add(t)
                    }
                    delay(1)
                }
            }
            delay(5)
            var createdVariant: Word? = null
            val afterTotalNs = measureNanoTime {
                createdVariant = afterRepo.insertVariantWordAfter(
                    baseWord = afterWords[0],
                    variantText = "词1 (文读)",
                    variantRemark = "变体备注",
                    copyFromWavFile = afterSrcWav,
                    speakerId = afterSpkId,
                    speakerNote = "文读音",
                    qualityStatus = "正常",
                    context = afterCtx
                )
            }
            afterRunning.set(false)
            afterWriterJob.join()

            val afterMaxTxHoldMs = afterDb.maxTxHoldNanos.get() / 1_000_000.0
            val afterMaxWriterWaitMs = (afterWriterWaitsNs.maxOrNull() ?: 0L) / 1_000_000.0

            println(
                String.format(
                    Locale.US,
                    "DESKTOP_JDBC_VARIANT_WAV_BENCHMARK: " +
                        "baselineTotalMs=%.2f, baselineMaxTxHoldMs=%.2f, baselineMaxWriterWaitMs=%.2f | " +
                        "afterTotalMs=%.2f, afterMaxTxHoldMs=%.2f, afterMaxWriterWaitMs=%.2f",
                    baselineTotalNs / 1_000_000.0,
                    baselineMaxTxHoldMs,
                    baselineMaxWriterWaitMs,
                    afterTotalNs / 1_000_000.0,
                    afterMaxTxHoldMs,
                    afterMaxWriterWaitMs
                )
            )

            assertTrue("Concurrent writer had errors: $afterWriterErrors", afterWriterErrors.isEmpty())
            assertNotNull("Variant word must be created", createdVariant)
            assertEquals("词1 (文读)", createdVariant!!.text)
            assertEquals(1, createdVariant!!.originalIndex)
            assertEquals("文读音", createdVariant!!.speakerNote)
            assertTrue("Variant word must be marked recorded", createdVariant!!.isRecorded)
            assertFalse("Variant recordingFile must be non-blank", createdVariant!!.recordingFile.isNullOrBlank())
            val copiedFile = File(File(afterCtx.getExternalFilesDir(null), "project_$afterProjId"), createdVariant!!.recordingFile!!)
            assertTrue("Copied WAV file must exist on disk", copiedFile.exists() && copiedFile.length() == wavBytes.size.toLong())
            assertTrue(
                "Expected afterMaxTxHoldMs ($afterMaxTxHoldMs) < baselineMaxTxHoldMs ($baselineMaxTxHoldMs)",
                afterMaxTxHoldMs < baselineMaxTxHoldMs
            )
        } finally {
            baselineDb.close()
            afterDb.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `regression test fails if disk IO re-enters withTransaction during createProjectWithParsedWords or insertVariantWordAfter`() = runBlocking {
        val tempDir = Files.createTempDirectory("phonacq_no_diskio_in_tx").toFile()
        val ctx = TestDesktopContext(File(tempDir, "env"))
        val db = InstrumentingAppDatabase(AppDatabase.createForTest(File(tempDir, "test.db")))
        try {
            val repo = ProjectRepository(db)
            val spkId = repo.createSpeaker("回归测试人", "女", 28, "广州", "", "")
            val parsedWords = stageDummyImages(ctx, count = 20, payloadBytes = 16 * 1024)
            val srcWav = File(tempDir, "src_take.wav").apply { writeBytes(buildMono16WavBytes(durationMs = 500)) }

            val diskMutationDetected = AtomicBoolean(false)
            var preFilesState: Map<String, Long> = emptyMap()
            var preCacheState: Map<String, Long> = emptyMap()

            db.onTxEnter = {
                preFilesState = snapshotDirectoryState(ctx.filesDir)
                preCacheState = snapshotDirectoryState(ctx.cacheDir)
            }
            db.onTxExit = {
                val postFilesState = snapshotDirectoryState(ctx.filesDir)
                val postCacheState = snapshotDirectoryState(ctx.cacheDir)
                if (preFilesState != postFilesState || preCacheState != postCacheState) {
                    diskMutationDetected.set(true)
                }
            }

            // 1. Project creation with 20 staged images
            val projId = repo.createProjectWithParsedWords(
                name = "回归图片项目",
                description = "",
                parsedWords = parsedWords,
                speakerId = spkId,
                enablePicturePrompts = true,
                context = ctx
            )
            assertFalse(
                "Disk I/O occurred inside withTransaction during createProjectWithParsedWords!",
                diskMutationDetected.get()
            )
            assertEquals(20, repo.getWordsForProjectSync(projId).size)

            // 2. Variant word insertion with WAV clone
            val firstWord = repo.getWordsForProjectSync(projId).first()
            val variant = repo.insertVariantWordAfter(
                baseWord = firstWord,
                variantText = "${firstWord.text} (异读)",
                variantRemark = "",
                copyFromWavFile = srcWav,
                speakerId = spkId,
                speakerNote = "回归记音",
                context = ctx
            )
            assertFalse(
                "Disk I/O occurred inside withTransaction during insertVariantWordAfter!",
                diskMutationDetected.get()
            )
            assertNotNull(variant)
            assertTrue(variant!!.isRecorded)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `failure injection in createProjectWithParsedWords deletes orphan project removes copied images and keeps staged drafts intact`() = runBlocking {
        val tempDir = Files.createTempDirectory("phonacq_create_fail_inject").toFile()
        val ctx = TestDesktopContext(File(tempDir, "env"))
        val db = InstrumentingAppDatabase(AppDatabase.createForTest(File(tempDir, "test.db")))
        try {
            val repo = ProjectRepository(db)
            val spkId = repo.createSpeaker("回滚测试人", "女", 26, "南京", "", "")
            val parsedWords = stageDummyImages(ctx, count = 10, payloadBytes = 8 * 1024)
            val stagingDir = WordImageManager.getDraftStagingDir(ctx)
            val expectedStagedFiles = (0 until 10).map { idx ->
                File(stagingDir, "bench_img_%03d.jpg".format(Locale.US, idx))
            }
            assertTrue(expectedStagedFiles.all { it.exists() && it.length() == 8 * 1024L })

            db.failNextInsertWords.set(true)
            var thrown: Throwable? = null
            try {
                repo.createProjectWithParsedWords(
                    name = "应回滚的项目",
                    description = "",
                    parsedWords = parsedWords,
                    speakerId = spkId,
                    enablePicturePrompts = true,
                    context = ctx
                )
                fail("Expected IllegalStateException from injected insertWords failure")
            } catch (e: IllegalStateException) {
                thrown = e
            }

            assertNotNull(thrown)
            assertEquals("Injected wordDao.insertWords failure", thrown!!.message)
            assertTrue(
                "Orphan project row must be deleted after word insertion failure",
                db.projectDao().getAllProjectsSync().isEmpty()
            )
            val projectDirs = ctx.filesDir.listFiles()?.filter { it.name.startsWith("project_") } ?: emptyList()
            val remainingProjectImages = projectDirs.flatMap { dir ->
                File(dir, WordImageManager.IMAGES_SUBDIR).listFiles()?.filter { it.isFile } ?: emptyList()
            }
            assertTrue(
                "Copied destination images must be deleted on failure, found: $remainingProjectImages",
                remainingProjectImages.isEmpty()
            )
            assertTrue(
                "All staged draft images must remain intact when commit fails",
                expectedStagedFiles.all { it.exists() && it.length() == 8 * 1024L }
            )
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `failure injection in insertVariantWordAfter deletes copied WAV and leaves no orphan variant word row`() = runBlocking {
        val tempDir = Files.createTempDirectory("phonacq_variant_fail_inject").toFile()
        val ctx = TestDesktopContext(File(tempDir, "env"))
        val db = InstrumentingAppDatabase(AppDatabase.createForTest(File(tempDir, "test.db")))
        try {
            val repo = ProjectRepository(db)
            val spkId = repo.createSpeaker("变体回滚人", "男", 40, "成都", "", "")
            val projId = repo.createProject("变体回滚项目", "", listOf("词A", "词B"), spkId)
            val baseWord = repo.getWordsForProjectSync(projId).sortedBy { it.originalIndex }.first()
            val srcWav = File(tempDir, "orig.wav").apply { writeBytes(buildMono16WavBytes(durationMs = 400)) }
            val projDir = File(ctx.getExternalFilesDir(null), "project_$projId")

            // Subcase 1: Failure during recording metadata persistence (Transaction 2)
            db.failNextInsertRecording.set(true)
            var thrownDbErr: Throwable? = null
            try {
                repo.insertVariantWordAfter(
                    baseWord = baseWord,
                    variantText = "词A (失败变体)",
                    variantRemark = "",
                    copyFromWavFile = srcWav,
                    speakerId = spkId,
                    speakerNote = "应回滚的记音",
                    context = ctx
                )
                fail("Expected IllegalStateException from injected insertRecording failure")
            } catch (e: IllegalStateException) {
                thrownDbErr = e
            }

            assertNotNull(thrownDbErr)
            val wordsAfterDbErr = repo.getWordsForProjectSync(projId)
            assertEquals("No orphan variant word row should remain", 2, wordsAfterDbErr.size)
            assertTrue(wordsAfterDbErr.none { it.text.contains("失败变体") })
            val wavFilesAfterDbErr = projDir.listFiles()?.filter { it.extension.equals("wav", ignoreCase = true) } ?: emptyList()
            assertTrue("Copied WAV file must be deleted on failure, found: $wavFilesAfterDbErr", wavFilesAfterDbErr.isEmpty())

            // Subcase 2: Failure during WAV copy outside transaction (source file disappears right after Tx 1)
            val disappearingWav = File(tempDir, "disappearing.wav").apply { writeBytes(buildMono16WavBytes(durationMs = 400)) }
            db.resetStats()
            db.onTxExit = { seq ->
                if (seq == 1) {
                    disappearingWav.delete()
                }
            }
            var thrownIoErr: Throwable? = null
            try {
                repo.insertVariantWordAfter(
                    baseWord = baseWord,
                    variantText = "词A (复制失败变体)",
                    variantRemark = "",
                    copyFromWavFile = disappearingWav,
                    speakerId = spkId,
                    speakerNote = "应回滚的记音2",
                    context = ctx
                )
                fail("Expected IOException / NoSuchFileException when WAV copy fails")
            } catch (t: Throwable) {
                thrownIoErr = t
            } finally {
                db.onTxExit = null
            }

            assertNotNull(thrownIoErr)
            val wordsAfterIoErr = repo.getWordsForProjectSync(projId)
            assertEquals("Compensating transaction must remove variant word after copy failure", 2, wordsAfterIoErr.size)
            assertTrue(wordsAfterIoErr.none { it.text.contains("复制失败变体") })
            val wavFilesAfterIoErr = projDir.listFiles()?.filter { it.extension.equals("wav", ignoreCase = true) } ?: emptyList()
            assertTrue("No WAV file should remain after copy failure, found: $wavFilesAfterIoErr", wavFilesAfterIoErr.isEmpty())
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
