package com.example

import android.app.Application
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppDatabase
import com.example.data.Project
import com.example.data.ProjectRepository
import com.example.data.Speaker
import com.example.data.Word
import com.example.utils.AudioBatchWorkerPool
import com.example.utils.ExportOptions
import com.example.utils.PraatCollectionExporter
import com.example.utils.SmartImportEngine
import com.example.utils.SmartImportPlanConfig
import com.example.utils.SmartImportPlatformBridge
import com.example.utils.SmartImportProgress
import com.example.utils.ZipUtility
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.sin
import kotlin.system.measureTimeMillis

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ParallelAudioWorkerPoolTest {

    private fun buildVoicedMono16WavBytes(
        sampleRate: Int = 16000,
        durationMs: Int = 360,
        baseFreqHz: Double = 185.0
    ): ByteArray {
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
        val leadFrames = frames / 8
        val tailStart = frames - leadFrames
        for (i in 0 until frames) {
            val env = when {
                i < leadFrames -> 0.02
                i > tailStart -> 0.02
                else -> 1.0
            }
            val t = i.toDouble() / sampleRate
            val f0 = baseFreqHz * (1.0 + 0.12 * sin(2.0 * PI * 1.5 * t))
            val sample = env * (
                9500.0 * sin(2.0 * PI * f0 * t) +
                    4200.0 * sin(2.0 * PI * 2.0 * f0 * t) +
                    2200.0 * sin(2.0 * PI * 3.0 * f0 * t)
                )
            buf.putShort(sample.toInt().coerceIn(-32767, 32767).toShort())
        }
        return buf.array()
    }

    private fun buildStereo16WavBytes(
        sampleRate: Int = 22050,
        durationMs: Int = 320,
        baseFreqHz: Double = 210.0
    ): ByteArray {
        val frames = (sampleRate * durationMs) / 1000
        val dataSize = frames * 4
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(2) // stereo -> forces normalization path
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 4)
        buf.putShort(4)
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataSize)
        for (i in 0 until frames) {
            val t = i.toDouble() / sampleRate
            val left = (11000.0 * sin(2.0 * PI * baseFreqHz * t)).toInt().toShort()
            val right = (9000.0 * sin(2.0 * PI * baseFreqHz * t)).toInt().toShort()
            buf.putShort(left)
            buf.putShort(right)
        }
        return buf.array()
    }

    private fun readZipEntriesOrdered(zipBytes: ByteArray): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                out.add(entry.name to zis.readBytes())
                zis.closeEntry()
            }
        }
        return out
    }

    private inline fun <T> withWorkerCount(count: Int?, block: () -> T): T {
        val prev = AudioBatchWorkerPool.workerCountOverrideForTesting
        AudioBatchWorkerPool.workerCountOverrideForTesting = count
        return try {
            block()
        } finally {
            AudioBatchWorkerPool.workerCountOverrideForTesting = prev
        }
    }

    private fun prepareSyntheticExportProject(
        app: Application,
        projectId: Long,
        wordCount: Int,
        durationMs: Int = 260
    ): Triple<Project, List<Pair<Speaker?, List<Word>>>, File> {
        val projectDir = File(app.getExternalFilesDir(null), "project_$projectId").apply {
            deleteRecursively()
            mkdirs()
        }
        val speaker = Speaker(
            id = 1L,
            name = "发音人甲",
            gender = "女",
            age = 30,
            dialect = "普通话",
            groupName = "测试组",
            notes = ""
        )
        val project = Project(
            id = projectId,
            name = "并行导出测试_$projectId",
            description = "测试描述",
            speakerId = speaker.id
        )
        val words = (0 until wordCount).map { idx ->
            val fileName = "word_${idx + 1}_speaker_1_1700000000_${idx}.wav"
            File(projectDir, fileName).writeBytes(
                buildVoicedMono16WavBytes(
                    sampleRate = 16000,
                    durationMs = durationMs,
                    baseFreqHz = 165.0 + (idx % 12) * 11.0
                )
            )
            Word(
                id = (idx + 1).toLong(),
                projectId = projectId,
                text = "词条${idx + 1}",
                remark = if (idx % 3 == 0) "备注$idx" else "",
                groupName = if (idx < wordCount / 2) "声调组A" else "声调组B",
                originalIndex = idx,
                isRecorded = true,
                recordingFile = fileName
            )
        }
        return Triple(project, listOf(speaker to words), projectDir)
    }

    @Test
    fun `export pipelines produce identical entry ordering and content between sequential and parallel execution`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val (projectSeq, pairsSeq, dirSeq) = prepareSyntheticExportProject(app, projectId = 9101L, wordCount = 12)
        val (projectPar, pairsPar, dirPar) = prepareSyntheticExportProject(app, projectId = 9102L, wordCount = 12)
        try {
            // 1. .teproj export
            val teprojOpts = ExportOptions(
                exportAsTeproj = true,
                includeAudio = true,
                includePraatTextGrid = true,
                includeAnalysis = false
            )
            val teprojSeqOut = ByteArrayOutputStream()
            val teprojParOut = ByteArrayOutputStream()
            val teprojSeqSummary = withWorkerCount(1) {
                ZipUtility.zipProjectMultiSpeaker(app, projectSeq, pairsSeq, teprojOpts, teprojSeqOut)
            }
            val teprojParSummary = withWorkerCount(null) {
                ZipUtility.zipProjectMultiSpeaker(app, projectPar, pairsPar, teprojOpts, teprojParOut)
            }
            assertTrue(teprojSeqSummary.success)
            assertTrue(teprojParSummary.success)
            assertEquals(teprojSeqSummary.wavCount, teprojParSummary.wavCount)
            assertEquals(teprojSeqSummary.textGridCount, teprojParSummary.textGridCount)
            val teprojSeqEntries = readZipEntriesOrdered(teprojSeqOut.toByteArray())
            val teprojParEntries = readZipEntriesOrdered(teprojParOut.toByteArray())
            assertEquals(teprojSeqEntries.map { it.first }, teprojParEntries.map { it.first })
            for (i in teprojSeqEntries.indices) {
                val name = teprojSeqEntries[i].first
                if (name.endsWith(".TextGrid") || name.endsWith(".wav")) {
                    assertArrayEquals("Mismatch in .teproj entry $name", teprojSeqEntries[i].second, teprojParEntries[i].second)
                }
            }

            // 2. Simple Mode ZIP with TextGrid
            val simpleOpts = ExportOptions(
                simpleModeExport = true,
                includeAudio = true,
                includePraatTextGrid = true
            )
            val simpleSeqOut = ByteArrayOutputStream()
            val simpleParOut = ByteArrayOutputStream()
            val simpleSeqSummary = withWorkerCount(1) {
                ZipUtility.zipProjectMultiSpeaker(app, projectSeq, pairsSeq, simpleOpts, simpleSeqOut)
            }
            val simpleParSummary = withWorkerCount(null) {
                ZipUtility.zipProjectMultiSpeaker(app, projectPar, pairsPar, simpleOpts, simpleParOut)
            }
            assertTrue(simpleSeqSummary.success)
            assertTrue(simpleParSummary.success)
            val simpleSeqEntries = readZipEntriesOrdered(simpleSeqOut.toByteArray())
            val simpleParEntries = readZipEntriesOrdered(simpleParOut.toByteArray())
            assertEquals(simpleSeqEntries.map { it.first }, simpleParEntries.map { it.first })
            for (i in simpleSeqEntries.indices) {
                val name = simpleSeqEntries[i].first
                if (name.endsWith(".TextGrid") || name.endsWith(".wav")) {
                    assertArrayEquals("Mismatch in Simple Mode entry $name", simpleSeqEntries[i].second, simpleParEntries[i].second)
                }
            }

            // 3. Table-free Praat Collection (text format -> exact byte equality)
            val praatOpts = ExportOptions(
                exportAsPraatCollection = true,
                praatCollectionBinary = false,
                includeAudio = true,
                includePraatTextGrid = true,
                includePraatSummaryTable = false
            )
            val praatSeqOut = ByteArrayOutputStream()
            val praatParOut = ByteArrayOutputStream()
            val praatSeqSummary = withWorkerCount(1) {
                PraatCollectionExporter.exportProjectAsPraatCollection(app, projectSeq, pairsSeq, praatOpts, praatSeqOut)
            }
            val praatParSummary = withWorkerCount(null) {
                PraatCollectionExporter.exportProjectAsPraatCollection(app, projectPar, pairsPar, praatOpts, praatParOut)
            }
            assertTrue(praatSeqSummary.success)
            assertTrue(praatParSummary.success)
            assertEquals(praatSeqSummary.objectCount, praatParSummary.objectCount)
            assertArrayEquals(
                "Table-free Praat Collection bytes must match identically",
                praatSeqOut.toByteArray(),
                praatParOut.toByteArray()
            )
        } finally {
            dirSeq.deleteRecursively()
            dirPar.deleteRecursively()
        }
    }

    @Test
    fun `SmartImportEngine executeImportPlan is deterministic and reports monotonic progress`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dbSeq = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val dbPar = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val srcDir = File(app.cacheDir, "smart_import_det_${System.nanoTime()}").apply { mkdirs() }
        val sessionSeq = SmartImportEngine.createSessionStagingDir(app)
        val sessionPar = SmartImportEngine.createSessionStagingDir(app)
        var projSeqId: Long? = null
        var projParId: Long? = null
        try {
            val wavFiles = (1..12).map { idx ->
                val f = File(srcDir, String.format("%03d_词%02d.wav", idx, idx))
                f.writeBytes(buildStereo16WavBytes(durationMs = 240, baseFreqHz = 180.0 + idx * 8.0))
                f
            }

            val repoSeq = ProjectRepository(dbSeq)
            val stagedSeq = SmartImportEngine.stageLocalFilesIntoPool(app, sessionSeq, emptyList(), wavFiles)
            val planSeq = SmartImportEngine.buildImportPlan(stagedSeq, emptyList(), emptyList(), SmartImportPlanConfig())
            val resSeq = withWorkerCount(1) {
                SmartImportEngine.executeImportPlan(
                    context = app,
                    repository = repoSeq,
                    plan = planSeq,
                    config = SmartImportPlanConfig(customNewProjectName = "顺序导入测试"),
                    existingProjects = emptyList(),
                    existingSpeakers = emptyList(),
                    defaultSpeakerId = null
                )
            }
            assertTrue(resSeq.summaryMessage, resSeq.success)
            projSeqId = resSeq.primaryProjectId!!

            val repoPar = ProjectRepository(dbPar)
            val stagedPar = SmartImportEngine.stageLocalFilesIntoPool(app, sessionPar, emptyList(), wavFiles)
            val planPar = SmartImportEngine.buildImportPlan(stagedPar, emptyList(), emptyList(), SmartImportPlanConfig())
            val progressHistory = Collections.synchronizedList(ArrayList<SmartImportProgress>())
            val resPar = withWorkerCount(null) {
                SmartImportEngine.executeImportPlan(
                    context = app,
                    repository = repoPar,
                    plan = planPar,
                    config = SmartImportPlanConfig(customNewProjectName = "并行导入测试"),
                    existingProjects = emptyList(),
                    existingSpeakers = emptyList(),
                    defaultSpeakerId = null,
                    onProgress = { progressHistory.add(it) }
                )
            }
            assertTrue(resPar.summaryMessage, resPar.success)
            projParId = resPar.primaryProjectId!!

            assertEquals(resSeq.importedAudioCount, resPar.importedAudioCount)
            assertEquals(12, resPar.importedAudioCount)

            val recsSeq = repoSeq.getRecordingsForProject(projSeqId).sortedBy { it.wordId }
            val recsPar = repoPar.getRecordingsForProject(projParId).sortedBy { it.wordId }
            assertEquals(recsSeq.size, recsPar.size)
            for (i in recsSeq.indices) {
                assertEquals(recsSeq[i].durationMs, recsPar[i].durationMs)
                assertEquals(recsSeq[i].qualityStatus, recsPar[i].qualityStatus)
                assertEquals(recsSeq[i].peakAmplitude, recsPar[i].peakAmplitude)
                assertEquals(recsSeq[i].avgRms, recsPar[i].avgRms, 0.001f)
            }

            // Verify monotonic progress updates
            assertTrue("Expected progress updates", progressHistory.size >= 12)
            for (i in 1 until progressHistory.size) {
                assertTrue(
                    "Progress fraction moved backward: ${progressHistory[i - 1].fraction} -> ${progressHistory[i].fraction}",
                    progressHistory[i].fraction >= progressHistory[i - 1].fraction
                )
            }
        } finally {
            projSeqId?.let { File(app.getExternalFilesDir(null), "project_$it").deleteRecursively() }
            projParId?.let { File(app.getExternalFilesDir(null), "project_$it").deleteRecursively() }
            srcDir.deleteRecursively()
            sessionSeq.deleteRecursively()
            sessionPar.deleteRecursively()
            dbSeq.close()
            dbPar.close()
        }
    }

    @Test
    fun `importProjectArchiveZip handles shared staged WAVs and Pass 6B identically in parallel`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dbSeq = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val dbPar = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val zipFile = File(app.cacheDir, "shared_staged_${System.nanoTime()}.zip")
        var projSeqId: Long? = null
        var projParId: Long? = null
        try {
            // Build archive with 8 words: 6 referencing a SHARED staged WAV in analysis_results.json (Pass 6A)
            // and 2 extra unmatched WAVs resolved by Pass 6B filename matcher.
            val sharedWavBytes = buildStereo16WavBytes(durationMs = 220, baseFreqHz = 200.0)
            val pass6bWavBytes = buildStereo16WavBytes(durationMs = 260, baseFreqHz = 250.0)
            ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                zos.putNextEntry(ZipEntry("word_list.txt"))
                val wl = (1..8).joinToString("\n") { i -> String.format("%03d\t词%02d", i, i) }
                zos.write(wl.toByteArray(Charsets.UTF_8))
                zos.closeEntry()

                val arr = JSONArray()
                for (i in 1..6) {
                    arr.put(
                        JSONObject().apply {
                            put("index", i)
                            put("speaker_code", "SPK01")
                            put("speaker_name", "发音人A")
                            put("word_text", String.format("词%02d", i))
                            put("file", "audio/shared_clip.wav")
                            put("speaker_note", "记音$i")
                        }
                    )
                }
                zos.putNextEntry(ZipEntry("analysis_results.json"))
                zos.write(arr.toString().toByteArray(Charsets.UTF_8))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("audio/shared_clip.wav"))
                zos.write(sharedWavBytes)
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("audio/007_词07.wav"))
                zos.write(pass6bWavBytes)
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("audio/008_词08.wav"))
                zos.write(pass6bWavBytes)
                zos.closeEntry()
            }

            val repoSeq = ProjectRepository(dbSeq)
            val sumSeq = withWorkerCount(1) {
                FileInputStream(zipFile).use { fis ->
                    ZipUtility.importProjectArchiveZip(app, repoSeq, fis, "shared_seq.zip")
                }
            }
            assertTrue(sumSeq.message, sumSeq.success)
            projSeqId = sumSeq.projectId

            val repoPar = ProjectRepository(dbPar)
            val sumPar = withWorkerCount(null) {
                FileInputStream(zipFile).use { fis ->
                    ZipUtility.importProjectArchiveZip(app, repoPar, fis, "shared_par.zip")
                }
            }
            assertTrue(sumPar.message, sumPar.success)
            projParId = sumPar.projectId

            assertEquals(8, sumSeq.wavCount)
            assertEquals(8, sumPar.wavCount)

            val recsSeq = repoSeq.getRecordingsForProject(projSeqId).sortedBy { it.wordId }
            val recsPar = repoPar.getRecordingsForProject(projParId).sortedBy { it.wordId }
            assertEquals(8, recsPar.size)
            for (i in recsSeq.indices) {
                assertEquals(recsSeq[i].durationMs, recsPar[i].durationMs)
                assertEquals(recsSeq[i].qualityStatus, recsPar[i].qualityStatus)
                assertEquals(recsSeq[i].peakAmplitude, recsPar[i].peakAmplitude)
                val parFile = File(File(app.getExternalFilesDir(null), "project_$projParId"), recsPar[i].recordingFile)
                assertTrue("Imported WAV missing: ${parFile.name}", parFile.exists() && parFile.length() > 44L)
            }
        } finally {
            projSeqId?.let { File(app.getExternalFilesDir(null), "project_$it").deleteRecursively() }
            projParId?.let { File(app.getExternalFilesDir(null), "project_$it").deleteRecursively() }
            zipFile.delete()
            dbSeq.close()
            dbPar.close()
        }
    }

    @Test
    fun `cancelling running import stops queued workers promptly and leaves no corrupt destination WAVs`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val srcDir = File(app.cacheDir, "cancel_import_${System.nanoTime()}").apply { mkdirs() }
        val sessionDir = SmartImportEngine.createSessionStagingDir(app)
        val startedWorkers = AtomicInteger(0)
        val firstWorkerEntered = CompletableDeferred<Unit>()
        try {
            // Create 20 fake compressed .mp3 files so they enter SmartImportPlatformBridge's compressed hook
            val fakeMp3s = (1..20).map { idx ->
                val f = File(srcDir, String.format("%03d_词%02d.mp3", idx, idx))
                f.writeBytes(ByteArray(256) { (it % 127).toByte() })
                f
            }
            val repo = ProjectRepository(db)
            val staged = SmartImportEngine.stageLocalFilesIntoPool(app, sessionDir, emptyList(), fakeMp3s)
            val plan = SmartImportEngine.buildImportPlan(staged, emptyList(), emptyList(), SmartImportPlanConfig())

            SmartImportPlatformBridge.compressedTranscodeHookForTesting = { _, outWav ->
                startedWorkers.incrementAndGet()
                // Write a partial corrupt header before sleeping so we verify cleanup deletes it
                outWav.parentFile?.mkdirs()
                outWav.writeBytes(ByteArray(32) { 0x55 })
                firstWorkerEntered.complete(Unit)
                try {
                    Thread.sleep(400)
                    outWav.writeBytes(buildVoicedMono16WavBytes(durationMs = 150))
                    true
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
            }

            val job = launch(Dispatchers.Default) {
                SmartImportEngine.executeImportPlan(
                    context = app,
                    repository = repo,
                    plan = plan,
                    config = SmartImportPlanConfig(customNewProjectName = "取消测试项目"),
                    existingProjects = emptyList(),
                    existingSpeakers = emptyList(),
                    defaultSpeakerId = null
                )
            }

            firstWorkerEntered.await()
            job.cancel("User cancelled import")
            job.join()
            assertTrue(job.isCancelled)

            // Queued workers must stop promptly without processing all 20 items
            assertTrue(
                "Expected queued workers to stop promptly, but ${startedWorkers.get()} started",
                startedWorkers.get() < 20
            )

            // Verify no corrupt destination WAV files remain in the created project directory
            val projects = db.projectDao().getAllProjectsSync()
            for (proj in projects) {
                val pDir = File(app.getExternalFilesDir(null), "project_${proj.id}")
                val lingeringWavs = pDir.listFiles()?.filter { it.extension.equals("wav", ignoreCase = true) }.orEmpty()
                assertTrue(
                    "Expected no lingering/corrupt WAV files after cancellation, found: ${lingeringWavs.map { it.name }}",
                    lingeringWavs.isEmpty()
                )
                pDir.deleteRecursively()
            }
        } finally {
            SmartImportPlatformBridge.compressedTranscodeHookForTesting = null
            srcDir.deleteRecursively()
            sessionDir.deleteRecursively()
            db.close()
        }
    }

    @Test
    fun `interrupting blocking export batch stops remaining queued tasks`() {
        val executed = AtomicInteger(0)
        val enteredFirst = CountDownLatch(1)
        val interrupted = AtomicInteger(0)
        val workerThread = Thread {
            try {
                AudioBatchWorkerPool.mapOrderedBlocking((0 until 24).toList()) { _, _ ->
                    executed.incrementAndGet()
                    enteredFirst.countDown()
                    Thread.sleep(250)
                    1
                }
            } catch (_: InterruptedException) {
                interrupted.incrementAndGet()
            }
        }
        workerThread.start()
        assertTrue(enteredFirst.await(2, TimeUnit.SECONDS))
        workerThread.interrupt()
        workerThread.join(3000)
        assertEquals(1, interrupted.get())
        assertTrue("Expected queued tasks to stop promptly, executed=${executed.get()}", executed.get() < 24)
    }

    @Test
    fun `compressed transcoding respects MediaCodec cap while uncompressed WAV uses full CPU pool`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val tempDir = File(app.cacheDir, "concurrency_cap_${System.nanoTime()}").apply { mkdirs() }
        try {
            val expectedCpuWorkers = AudioBatchWorkerPool.effectiveCpuWorkerCount()
            val expectedCodecCap = AudioBatchWorkerPool.codecWorkerCount
            assertTrue("codecWorkerCount must be 2..3, was $expectedCodecCap", expectedCodecCap in 2..3)
            assertTrue("cpuWorkerCount must be 2..6, was ${AudioBatchWorkerPool.cpuWorkerCount}", AudioBatchWorkerPool.cpuWorkerCount in 2..6)

            // 1. Compressed audio transcoding must stay <= codecWorkerCount
            val compressedInputs = (0 until 12).map { i ->
                File(tempDir, "in_$i.mp3").apply { writeBytes(ByteArray(128) { 1 }) }
            }
            val compressedOutputs = (0 until 12).map { i -> File(tempDir, "out_comp_$i.wav") }
            val wavTemplate = buildVoicedMono16WavBytes(durationMs = 120)

            AudioBatchWorkerPool.resetConcurrencyMetricsForTesting()
            SmartImportPlatformBridge.compressedTranscodeHookForTesting = { _, out ->
                Thread.sleep(60)
                out.writeBytes(wavTemplate)
                true
            }
            val compResults = AudioBatchWorkerPool.mapOrderedSuspend(compressedInputs) { idx, file ->
                SmartImportPlatformBridge.transcodeAudioToMono16Wav(app, file, compressedOutputs[idx])
            }
            assertTrue(compResults.all { it })
            val peakCodec = AudioBatchWorkerPool.peakCompressedTranscodeConcurrencyForTesting()
            assertTrue(
                "Compressed transcode peak concurrency ($peakCodec) exceeded codec cap ($expectedCodecCap)",
                peakCodec <= expectedCodecCap
            )
            if (expectedCodecCap >= 2) {
                assertTrue("Expected parallel compressed transcoding (>=2), got $peakCodec", peakCodec >= 2)
            }

            // 2. Uncompressed WAV normalization uses full CPU pool without touching codec permits
            val wavInputs = (0 until 16).map { i ->
                File(tempDir, "in_wav_$i.wav").apply { writeBytes(buildStereo16WavBytes(durationMs = 200)) }
            }
            val wavOutputs = (0 until 16).map { i -> File(tempDir, "out_wav_$i.wav") }
            AudioBatchWorkerPool.resetConcurrencyMetricsForTesting()
            val wavResults = AudioBatchWorkerPool.mapOrderedSuspend(wavInputs) { idx, file ->
                val ok = SmartImportPlatformBridge.transcodeAudioToMono16Wav(app, file, wavOutputs[idx])
                Thread.sleep(40)
                ok
            }
            assertTrue(wavResults.all { it })
            assertEquals(0, AudioBatchWorkerPool.peakCompressedTranscodeConcurrencyForTesting())
            val peakCpu = AudioBatchWorkerPool.peakCpuConcurrencyForTesting()
            if (expectedCpuWorkers >= 4) {
                assertTrue(
                    "Expected uncompressed WAV batch to use full CPU pool (> codec cap $expectedCodecCap or == $expectedCpuWorkers), peakCpu=$peakCpu",
                    peakCpu >= minOf(expectedCpuWorkers, 4)
                )
            }
        } finally {
            SmartImportPlatformBridge.compressedTranscodeHookForTesting = null
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `benchmark 128 WAV corpus shows clear multi-core speedup for export and import pipelines`() = runBlocking {
        val cores = Runtime.getRuntime().availableProcessors()
        assumeTrue("Multi-core benchmark requires >= 2 cores, detected $cores", cores >= 2)

        val app = ApplicationProvider.getApplicationContext<Application>()
        val corpusSize = 128

        // --- Export Benchmarks (separate projectDirs so parallel run gets zero cache hits from baseline) ---
        val (projTeprojSeq, pairsTeprojSeq, dirTeprojSeq) = prepareSyntheticExportProject(app, 9201L, corpusSize, durationMs = 320)
        val (projTeprojPar, pairsTeprojPar, dirTeprojPar) = prepareSyntheticExportProject(app, 9202L, corpusSize, durationMs = 320)
        val (projPraatSeq, pairsPraatSeq, dirPraatSeq) = prepareSyntheticExportProject(app, 9203L, corpusSize, durationMs = 320)
        val (projPraatPar, pairsPraatPar, dirPraatPar) = prepareSyntheticExportProject(app, 9204L, corpusSize, durationMs = 320)

        // --- Import Benchmarks (128 stereo WAVs -> normalization + SpeechQualityEvaluator) ---
        val importSrcDir = File(app.cacheDir, "bench_import_src_${System.nanoTime()}").apply { mkdirs() }
        val importZipFile = File(app.cacheDir, "bench_archive_${System.nanoTime()}.zip")
        val dbSmartSeq = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val dbSmartPar = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val dbZipSeq = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val dbZipPar = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val sessionSeq = SmartImportEngine.createSessionStagingDir(app)
        val sessionPar = SmartImportEngine.createSessionStagingDir(app)
        var smartSeqProjId: Long? = null
        var smartParProjId: Long? = null
        var zipSeqProjId: Long? = null
        var zipParProjId: Long? = null

        try {
            // 1. Export: ZipUtility (.teproj)
            val teprojOpts = ExportOptions(exportAsTeproj = true, includeAudio = true, includePraatTextGrid = true, includeAnalysis = false)
            val teprojSeqMs = measureTimeMillis {
                val sum = withWorkerCount(1) {
                    ZipUtility.zipProjectMultiSpeaker(app, projTeprojSeq, pairsTeprojSeq, teprojOpts, ByteArrayOutputStream())
                }
                assertTrue(sum.success)
                assertEquals(corpusSize, sum.wavCount)
            }
            val teprojParMs = measureTimeMillis {
                val sum = withWorkerCount(null) {
                    ZipUtility.zipProjectMultiSpeaker(app, projTeprojPar, pairsTeprojPar, teprojOpts, ByteArrayOutputStream())
                }
                assertTrue(sum.success)
                assertEquals(corpusSize, sum.wavCount)
            }

            // 2. Export: PraatCollectionExporter (includeTable = false)
            val praatOpts = ExportOptions(
                exportAsPraatCollection = true,
                praatCollectionBinary = true,
                includeAudio = true,
                includePraatTextGrid = true,
                includePraatSummaryTable = false
            )
            val praatSeqMs = measureTimeMillis {
                val sum = withWorkerCount(1) {
                    PraatCollectionExporter.exportProjectAsPraatCollection(app, projPraatSeq, pairsPraatSeq, praatOpts, ByteArrayOutputStream())
                }
                assertTrue(sum.success)
                assertEquals(corpusSize, sum.wavCount)
            }
            val praatParMs = measureTimeMillis {
                val sum = withWorkerCount(null) {
                    PraatCollectionExporter.exportProjectAsPraatCollection(app, projPraatPar, pairsPraatPar, praatOpts, ByteArrayOutputStream())
                }
                assertTrue(sum.success)
                assertEquals(corpusSize, sum.wavCount)
            }

            // Prepare 128 realistic 44.1kHz stereo WAV files for SmartImport and Archive ZIP Import
            val wavFiles = (1..corpusSize).map { i ->
                val f = File(importSrcDir, String.format("%03d_词%03d.wav", i, i))
                f.writeBytes(buildStereo16WavBytes(sampleRate = 44100, durationMs = 900, baseFreqHz = 175.0 + (i % 15) * 9.0))
                f
            }
            ZipOutputStream(FileOutputStream(importZipFile)).use { zos ->
                zos.putNextEntry(ZipEntry("word_list.txt"))
                zos.write((1..corpusSize).joinToString("\n") { i -> String.format("%03d\t词%03d", i, i) }.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                for (f in wavFiles) {
                    zos.putNextEntry(ZipEntry("audio/${f.name}"))
                    zos.write(f.readBytes())
                    zos.closeEntry()
                }
            }

            // 3. Import: SmartImportEngine.executeImportPlan
            val repoSmartSeq = ProjectRepository(dbSmartSeq)
            val stagedSmartSeq = SmartImportEngine.stageLocalFilesIntoPool(app, sessionSeq, emptyList(), wavFiles)
            val planSmartSeq = SmartImportEngine.buildImportPlan(stagedSmartSeq, emptyList(), emptyList(), SmartImportPlanConfig())
            val smartSeqMs = measureTimeMillis {
                val res = withWorkerCount(1) {
                    SmartImportEngine.executeImportPlan(
                        context = app,
                        repository = repoSmartSeq,
                        plan = planSmartSeq,
                        config = SmartImportPlanConfig(customNewProjectName = "基准导入"),
                        existingProjects = emptyList(),
                        existingSpeakers = emptyList(),
                        defaultSpeakerId = null
                    )
                }
                assertTrue(res.summaryMessage, res.success)
                assertEquals(corpusSize, res.importedAudioCount)
                smartSeqProjId = res.primaryProjectId
            }

            val repoSmartPar = ProjectRepository(dbSmartPar)
            val stagedSmartPar = SmartImportEngine.stageLocalFilesIntoPool(app, sessionPar, emptyList(), wavFiles)
            val planSmartPar = SmartImportEngine.buildImportPlan(stagedSmartPar, emptyList(), emptyList(), SmartImportPlanConfig())
            val smartParMs = measureTimeMillis {
                val res = withWorkerCount(null) {
                    SmartImportEngine.executeImportPlan(
                        context = app,
                        repository = repoSmartPar,
                        plan = planSmartPar,
                        config = SmartImportPlanConfig(customNewProjectName = "并行导入"),
                        existingProjects = emptyList(),
                        existingSpeakers = emptyList(),
                        defaultSpeakerId = null
                    )
                }
                assertTrue(res.summaryMessage, res.success)
                assertEquals(corpusSize, res.importedAudioCount)
                smartParProjId = res.primaryProjectId
            }

            // 4. Import: ZipUtility.importProjectArchiveZip
            val repoZipSeq = ProjectRepository(dbZipSeq)
            val zipSeqMs = measureTimeMillis {
                val res = withWorkerCount(1) {
                    FileInputStream(importZipFile).use { fis ->
                        ZipUtility.importProjectArchiveZip(app, repoZipSeq, fis, "bench_seq.zip")
                    }
                }
                assertTrue(res.message, res.success)
                assertEquals(corpusSize, res.wavCount)
                zipSeqProjId = res.projectId
            }

            val repoZipPar = ProjectRepository(dbZipPar)
            val zipParMs = measureTimeMillis {
                val res = withWorkerCount(null) {
                    FileInputStream(importZipFile).use { fis ->
                        ZipUtility.importProjectArchiveZip(app, repoZipPar, fis, "bench_par.zip")
                    }
                }
                assertTrue(res.message, res.success)
                assertEquals(corpusSize, res.wavCount)
                zipParProjId = res.projectId
            }

            val teprojSpeedup = teprojSeqMs.toDouble() / teprojParMs.coerceAtLeast(1L)
            val praatSpeedup = praatSeqMs.toDouble() / praatParMs.coerceAtLeast(1L)
            val smartSpeedup = smartSeqMs.toDouble() / smartParMs.coerceAtLeast(1L)
            val zipSpeedup = zipSeqMs.toDouble() / zipParMs.coerceAtLeast(1L)

            println(
                "BENCHMARK (corpus=$corpusSize WAVs, cores=$cores, cpuWorkers=${AudioBatchWorkerPool.cpuWorkerCount}):\n" +
                    "  ZipUtility (.teproj):         baseline=${teprojSeqMs}ms, parallel=${teprojParMs}ms, speedup=${String.format("%.2fx", teprojSpeedup)}\n" +
                    "  PraatCollection (no table):   baseline=${praatSeqMs}ms, parallel=${praatParMs}ms, speedup=${String.format("%.2fx", praatSpeedup)}\n" +
                    "  SmartImportEngine:            baseline=${smartSeqMs}ms, parallel=${smartParMs}ms, speedup=${String.format("%.2fx", smartSpeedup)}\n" +
                    "  ZipUtility archive import:    baseline=${zipSeqMs}ms, parallel=${zipParMs}ms, speedup=${String.format("%.2fx", zipSpeedup)}"
            )

            assertTrue("Expected ZipUtility .teproj speedup > 1.3x, got ${String.format("%.2fx", teprojSpeedup)} (${teprojSeqMs}ms -> ${teprojParMs}ms)", teprojSpeedup >= 1.3)
            assertTrue("Expected PraatCollection speedup > 1.3x, got ${String.format("%.2fx", praatSpeedup)} (${praatSeqMs}ms -> ${praatParMs}ms)", praatSpeedup >= 1.3)
            assertTrue("Expected SmartImportEngine speedup > 1.3x, got ${String.format("%.2fx", smartSpeedup)} (${smartSeqMs}ms -> ${smartParMs}ms)", smartSpeedup >= 1.3)
            assertTrue("Expected ZipUtility archive import speedup > 1.2x, got ${String.format("%.2fx", zipSpeedup)} (${zipSeqMs}ms -> ${zipParMs}ms)", zipSpeedup >= 1.2)
        } finally {
            dirTeprojSeq.deleteRecursively()
            dirTeprojPar.deleteRecursively()
            dirPraatSeq.deleteRecursively()
            dirPraatPar.deleteRecursively()
            smartSeqProjId?.let { File(app.getExternalFilesDir(null), "project_$it").deleteRecursively() }
            smartParProjId?.let { File(app.getExternalFilesDir(null), "project_$it").deleteRecursively() }
            zipSeqProjId?.let { File(app.getExternalFilesDir(null), "project_$it").deleteRecursively() }
            zipParProjId?.let { File(app.getExternalFilesDir(null), "project_$it").deleteRecursively() }
            importSrcDir.deleteRecursively()
            importZipFile.delete()
            sessionSeq.deleteRecursively()
            sessionPar.deleteRecursively()
            dbSmartSeq.close()
            dbSmartPar.close()
            dbZipSeq.close()
            dbZipPar.close()
        }
    }
}
