package com.example

import com.example.audio.AcousticAnalyzer
import com.example.audio.AcousticEngineMode
import com.example.audio.AcousticFeatureDiskCache
import com.example.audio.FormantAnchorFrame
import com.example.audio.SyllableFormantTrajectory
import com.example.audio.VowelGlideType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sin

class AcousticFeatureDiskCacheConcurrencyTest {

    private fun buildSampleAnalysis(seed: Int): AcousticAnalyzer.AnalysisResult {
        val basePitch = 180f + (seed % 60)
        return AcousticAnalyzer.AnalysisResult(
            isValidVoiced = true,
            intensityDbfs = -16.4f,
            peakDbfs = -3.2f,
            snrDb = 29.5f,
            jitterPercent = 0.42f,
            shimmerPercent = 2.15f,
            pitchMean = basePitch,
            pitchMin = basePitch - 20f,
            pitchMax = basePitch + 25f,
            pitchRange = "${(basePitch - 20f).toInt()}-${(basePitch + 25f).toInt()}Hz",
            isPitchCalibrated = true,
            chaoToneNumbers = "35",
            toneCode = "T2",
            toneDesc = "高升调",
            toneTrajectory = "3->5",
            contourPoints = listOf(0.45f, 0.55f, 0.68f, 0.82f, 0.94f),
            rawVoicedPitches = listOf(basePitch - 15f, basePitch - 5f, basePitch + 5f, basePitch + 15f),
            speakerF1 = listOf(520),
            speakerF2 = listOf(1480),
            segmentCount = 1,
            segments = listOf(AcousticAnalyzer.SegmentInterval(0.05, 0.38, "花$seed")),
            creakyBreaks = 0,
            voicedDurationMs = 310,
            totalDurationMs = 460,
            syllableToneNumbers = listOf("35"),
            speakerF3 = listOf(2620),
            formantTrajectories = listOf(
                SyllableFormantTrajectory(
                    syllableIndex = 0,
                    syllableLabel = "花$seed",
                    vowelType = VowelGlideType.DIPHTHONG,
                    anchors = listOf(
                        FormantAnchorFrame(0.2f, 0.11f, 410, 920, 2500, 0.91f),
                        FormantAnchorFrame(0.8f, 0.31f, 760, 1340, 2610, 0.88f)
                    ),
                    onsetF1 = 410,
                    onsetF2 = 920,
                    nucleusF1 = 580,
                    nucleusF2 = 1150,
                    nucleusF3 = 2560,
                    targetF1 = 760,
                    targetF2 = 1340,
                    barkGlideSpan = 2.1f,
                    trajectoryAngleDeg = 42.5f,
                    trajectorySummary = "ua"
                )
            ),
            isCheckedTone = false,
            checkedToneRatio = 1.0f,
            syllableCheckedFlags = listOf(false),
            syllableNeutralFlags = listOf(false),
            syllableVoicedMs = listOf(310)
        )
    }

    private fun writeSyntheticToneWav(targetFile: File, freqHz: Double = 220.0, durationMs: Int = 250) {
        val sr = 16000
        val totalSamples = sr * durationMs / 1000
        val pcm = ShortArray(totalSamples)
        for (i in 0 until totalSamples) {
            val env = when {
                i < sr / 50 -> i.toDouble() / (sr / 50)
                i > totalSamples - sr / 50 -> (totalSamples - i).toDouble() / (sr / 50)
                else -> 1.0
            }.coerceIn(0.0, 1.0)
            pcm[i] = (sin(2.0 * Math.PI * freqHz * i / sr) * 14000.0 * env).toInt().toShort()
        }
        val dataBytes = pcm.size * 2
        val bb = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray())
        bb.putInt(36 + dataBytes)
        bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray())
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(1)
        bb.putInt(sr)
        bb.putInt(sr * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray())
        bb.putInt(dataBytes)
        for (s in pcm) bb.putShort(s)
        targetFile.writeBytes(bb.array())
    }

    @Test
    fun concurrentPutAnalysisCoalescesAutoFlushesAndPersistsAllEntries() {
        val tempDir = Files.createTempDirectory("phonacq_concurrent_flush_test").toFile()
        val workers = Executors.newFixedThreadPool(4)
        try {
            AcousticFeatureDiskCache.resetTestStats()
            AcousticFeatureDiskCache.clearMemoryIndex()

            val entryCount = 120
            val files = List(entryCount) { i ->
                File(tempDir, "word_${i}_speaker_1_1700000000000.wav").apply {
                    writeBytes(ByteArray(128) { (it + i).toByte() })
                }
            }
            val keys = files.mapIndexed { i, f ->
                AcousticFeatureDiskCache.buildAnalysisKey(f, "女", 1, 150, 310, 290, "字$i")
            }
            val results = List(entryCount) { i -> buildSampleAnalysis(i) }

            val activeFlushes = AtomicInteger(0)
            val maxConcurrentFlushes = AtomicInteger(0)
            AcousticFeatureDiskCache.beforeFlushWriteHookForTest = { dir ->
                if (dir.absolutePath == tempDir.absolutePath) {
                    val active = activeFlushes.incrementAndGet()
                    maxConcurrentFlushes.accumulateAndGet(active, ::maxOf)
                    try {
                        Thread.sleep(15L)
                    } finally {
                        activeFlushes.decrementAndGet()
                    }
                }
            }

            val startGate = CountDownLatch(1)
            val doneGate = CountDownLatch(entryCount)
            for (i in 0 until entryCount) {
                workers.submit {
                    startGate.await(5, TimeUnit.SECONDS)
                    try {
                        AcousticFeatureDiskCache.putAnalysis(files[i], keys[i], results[i], deferFlush = false)
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue("Worker threads timed out", doneGate.await(10, TimeUnit.SECONDS))

            // Synchronous flushProject must ensure all 120 entries are durably written before returning
            AcousticFeatureDiskCache.flushProject(tempDir)
            AcousticFeatureDiskCache.awaitIdleForTest()

            assertEquals(
                "At most one active flush should execute at a time per project store",
                1,
                maxConcurrentFlushes.get()
            )
            val totalFlushes = AcousticFeatureDiskCache.diskFlushCountForTest.get()
            assertTrue("Expected at least 1 disk flush, got $totalFlushes", totalFlushes >= 1L)
            assertTrue(
                "Expected coalesced flushes (< 5 for 120 entries), got $totalFlushes",
                totalFlushes < 5L
            )

            // Verify persistence across in-memory cache restart
            AcousticFeatureDiskCache.clearMemoryIndex()
            for (i in 0 until entryCount) {
                val restored = AcousticFeatureDiskCache.getAnalysis(files[i], keys[i])
                assertNotNull("Missing persisted entry $i", restored)
                assertEquals(results[i], restored)
            }
        } finally {
            workers.shutdownNow()
            AcousticFeatureDiskCache.resetTestStats()
            AcousticFeatureDiskCache.deleteProjectCache(tempDir)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun deleteProjectCacheRacingWithScheduledAutoFlushLeavesNoCacheOrTempFiles() {
        val tempDir = Files.createTempDirectory("phonacq_delete_race_test").toFile()
        try {
            val cacheFile = File(tempDir, ".phonacq_acoustic_cache_v1.bin")
            val tmpFile = File(tempDir, ".phonacq_acoustic_cache_v1.bin.tmp")
            val files = List(40) { i ->
                File(tempDir, "word_${i}_speaker_1_1700000000000.wav").apply {
                    writeBytes(ByteArray(128) { i.toByte() })
                }
            }
            val keys = files.mapIndexed { i, f ->
                AcousticFeatureDiskCache.buildAnalysisKey(f, "女", 1, 150, 310, 290, "删$i")
            }
            val sample = buildSampleAnalysis(1)

            // Part 1: Deterministic mid-write race where deleteProjectCache arrives while async flush holds ioLock
            AcousticFeatureDiskCache.resetTestStats()
            AcousticFeatureDiskCache.clearMemoryIndex()
            val flushEntered = CountDownLatch(1)
            val allowFlushToContinue = CountDownLatch(1)
            AcousticFeatureDiskCache.beforeFlushWriteHookForTest = { dir ->
                if (dir.absolutePath == tempDir.absolutePath) {
                    flushEntered.countDown()
                    allowFlushToContinue.await(5, TimeUnit.SECONDS)
                }
            }

            for (i in 0 until 30) {
                AcousticFeatureDiskCache.putAnalysis(files[i], keys[i], sample, deferFlush = false)
            }
            assertTrue("Async flush did not start in time", flushEntered.await(5, TimeUnit.SECONDS))

            val deleteThread = Thread {
                AcousticFeatureDiskCache.deleteProjectCache(tempDir)
            }
            deleteThread.start()
            Thread.sleep(25L) // Let deleteThread contend on store.ioLock
            allowFlushToContinue.countDown()
            deleteThread.join(5_000L)
            assertFalse("deleteProjectCache thread hung", deleteThread.isAlive)

            AcousticFeatureDiskCache.awaitIdleForTest()
            assertFalse("Cache file must not exist after deleteProjectCache race", cacheFile.exists())
            assertFalse("Temp cache file must not exist after deleteProjectCache race", tmpFile.exists())

            // Part 2: Repeated concurrent race iterations between queued/running auto-flushes and deleteProjectCache
            AcousticFeatureDiskCache.resetTestStats()
            for (iter in 0 until 15) {
                for (i in 0 until 32) {
                    AcousticFeatureDiskCache.putAnalysis(files[i], keys[i], sample, deferFlush = false)
                }
                AcousticFeatureDiskCache.deleteProjectCache(tempDir)
                AcousticFeatureDiskCache.awaitIdleForTest()
                assertFalse("Cache file recreated on iter $iter", cacheFile.exists())
                assertFalse("Temp cache file left behind on iter $iter", tmpFile.exists())
            }
        } finally {
            AcousticFeatureDiskCache.resetTestStats()
            AcousticFeatureDiskCache.deleteProjectCache(tempDir)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun deferredBatchAnalysisWritesCacheOnceAtBatchEnd() {
        val tempDir = Files.createTempDirectory("phonacq_single_flush_batch_test").toFile()
        try {
            AcousticAnalyzer.clearCache()
            AcousticFeatureDiskCache.resetTestStats()

            // 30 words > AUTO_FLUSH_DIRTY_THRESHOLD (24)
            val wavFiles = List(30) { i ->
                File(tempDir, "word_${i}_speaker_1_1700000000000.wav").also { f ->
                    writeSyntheticToneWav(f, freqHz = 200.0 + (i % 10) * 5.0, durationMs = 240)
                }
            }

            for ((i, f) in wavFiles.withIndex()) {
                val res = AcousticAnalyzer.analyzeByGender(
                    file = f,
                    speakerGender = "女",
                    segmentCount = 1,
                    segmentLabels = listOf("词$i"),
                    engineMode = AcousticEngineMode.CLASSIC,
                    deferFlush = true
                )
                assertNotNull("Expected analysis result for word $i", res)
            }

            AcousticFeatureDiskCache.awaitIdleForTest()
            assertEquals(
                "Deferred batch must not flush to disk before explicit flushProject",
                0L,
                AcousticFeatureDiskCache.diskFlushCountForTest.get()
            )

            AcousticFeatureDiskCache.flushProject(tempDir)
            assertEquals(
                "Batch run should write the cache file exactly once",
                1L,
                AcousticFeatureDiskCache.diskFlushCountForTest.get()
            )

            // Verify all 30 entries are present on disk after clearing memory caches
            AcousticAnalyzer.clearCache()
            for ((i, f) in wavFiles.withIndex()) {
                assertTrue(
                    "Expected word $i to be cached on disk",
                    AcousticAnalyzer.isAnalysisCached(
                        file = f,
                        speakerGender = "女",
                        segmentCount = 1,
                        segmentLabels = listOf("词$i"),
                        engineMode = AcousticEngineMode.CLASSIC
                    )
                )
            }
        } finally {
            AcousticFeatureDiskCache.resetTestStats()
            AcousticFeatureDiskCache.deleteProjectCache(tempDir)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun concurrent500WordPutAnalysisDoesNotBlockCallersOnIoLock() {
        val deferredDir = Files.createTempDirectory("phonacq_bench_deferred").toFile()
        val asyncDir = Files.createTempDirectory("phonacq_bench_async").toFile()
        val workers = Executors.newFixedThreadPool(4)
        try {
            val wordCount = 500
            val deferredFiles = List(wordCount) { i ->
                File(deferredDir, "word_${i}_speaker_1_1700000000000.wav").apply {
                    writeBytes(ByteArray(64) { i.toByte() })
                }
            }
            val asyncFiles = List(wordCount) { i ->
                File(asyncDir, "word_${i}_speaker_1_1700000000000.wav").apply {
                    writeBytes(ByteArray(64) { i.toByte() })
                }
            }
            val deferredKeys = deferredFiles.mapIndexed { i, f ->
                AcousticFeatureDiskCache.buildAnalysisKey(f, "女", 1, 150, 310, 290, "w$i")
            }
            val asyncKeys = asyncFiles.mapIndexed { i, f ->
                AcousticFeatureDiskCache.buildAnalysisKey(f, "女", 1, 150, 310, 290, "w$i")
            }
            val samples = List(wordCount) { i -> buildSampleAnalysis(i) }

            // Warmup JIT and disk cache paths
            for (i in 0 until wordCount) {
                AcousticFeatureDiskCache.putAnalysis(deferredFiles[i], deferredKeys[i], samples[i], deferFlush = true)
            }
            AcousticFeatureDiskCache.flushProject(deferredDir)
            AcousticFeatureDiskCache.deleteProjectCache(deferredDir)

            // Measure deferred-flush baseline (deferFlush = true + single flushProject)
            val deferredTrials = LongArray(5)
            for (t in deferredTrials.indices) {
                AcousticFeatureDiskCache.deleteProjectCache(deferredDir)
                val startNs = System.nanoTime()
                val latch = CountDownLatch(wordCount)
                for (i in 0 until wordCount) {
                    workers.submit {
                        try {
                            AcousticFeatureDiskCache.putAnalysis(deferredFiles[i], deferredKeys[i], samples[i], deferFlush = true)
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                assertTrue(latch.await(10, TimeUnit.SECONDS))
                AcousticFeatureDiskCache.flushProject(deferredDir)
                deferredTrials[t] = System.nanoTime() - startNs
            }

            // Measure concurrent non-deferred auto-flush (deferFlush = false)
            val asyncCallerTrials = LongArray(5)
            val asyncTotalTrials = LongArray(5)
            for (t in asyncCallerTrials.indices) {
                AcousticFeatureDiskCache.deleteProjectCache(asyncDir)
                AcousticFeatureDiskCache.awaitIdleForTest()
                val startNs = System.nanoTime()
                val latch = CountDownLatch(wordCount)
                for (i in 0 until wordCount) {
                    workers.submit {
                        try {
                            AcousticFeatureDiskCache.putAnalysis(asyncFiles[i], asyncKeys[i], samples[i], deferFlush = false)
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                assertTrue(latch.await(10, TimeUnit.SECONDS))
                val callersDoneNs = System.nanoTime() - startNs
                AcousticFeatureDiskCache.flushProject(asyncDir)
                AcousticFeatureDiskCache.awaitIdleForTest()
                val totalNs = System.nanoTime() - startNs
                asyncCallerTrials[t] = callersDoneNs
                asyncTotalTrials[t] = totalNs
            }

            val medianDeferredMs = deferredTrials.sorted()[deferredTrials.size / 2] / 1_000_000.0
            val medianAsyncCallerMs = asyncCallerTrials.sorted()[asyncCallerTrials.size / 2] / 1_000_000.0
            val medianAsyncTotalMs = asyncTotalTrials.sorted()[asyncTotalTrials.size / 2] / 1_000_000.0
            println(
                "500-word benchmark: deferred+flush=%.2fms, async(deferFlush=false) callers=%.2fms, async+flush=%.2fms"
                    .format(medianDeferredMs, medianAsyncCallerMs, medianAsyncTotalMs)
            )

            // Caller threads with deferFlush=false should not stall on ioLock (faster than full deferred+flush)
            assertTrue(
                "Expected non-blocking caller threads (callers=%.2fms vs deferred+flush=%.2fms)"
                    .format(medianAsyncCallerMs, medianDeferredMs),
                medianAsyncCallerMs <= medianDeferredMs * 1.10 + 5.0
            )
            // Verify all 500 entries persisted in asyncDir
            AcousticFeatureDiskCache.clearMemoryIndex()
            for (i in 0 until wordCount) {
                assertNotNull("Missing entry $i in asyncDir", AcousticFeatureDiskCache.getAnalysis(asyncFiles[i], asyncKeys[i]))
            }
        } finally {
            workers.shutdownNow()
            AcousticFeatureDiskCache.resetTestStats()
            AcousticFeatureDiskCache.deleteProjectCache(deferredDir)
            AcousticFeatureDiskCache.deleteProjectCache(asyncDir)
            deferredDir.deleteRecursively()
            asyncDir.deleteRecursively()
        }
    }
}
