package com.example.audio

import com.example.viewmodel.computeSpeakerPitchSpanFromFiles
import com.example.viewmodel.computeSpeakerPitchSpanFromPitches
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin

class ParallelPitchCalibrationTest {

    @Before
    fun setUp() {
        AcousticAnalyzer.clearCache()
        AcousticAnalyzer.resetTestStats()
        AcousticFeatureDiskCache.resetTestStats()
    }

    @After
    fun tearDown() {
        AcousticAnalyzer.clearCache()
        AcousticAnalyzer.resetTestStats()
        AcousticFeatureDiskCache.resetTestStats()
    }

    private fun writeHarmonicVoicedWav(
        target: File,
        f0StartHz: Double,
        f0EndHz: Double,
        sampleRate: Int = 16000,
        durationMs: Int = 550,
        noiseStd: Double = 0.0,
        seed: Long = 42L
    ) {
        val totalSamples = (sampleRate * durationMs) / 1000
        val leadSilence = (sampleRate * 80) / 1000
        val tailSilence = (sampleRate * 80) / 1000
        val activeLen = (totalSamples - leadSilence - tailSilence).coerceAtLeast(1)
        val rng = Random(seed)
        val pcm = ShortArray(totalSamples)
        var phase = 0.0

        for (i in 0 until totalSamples) {
            val signal = if (i in leadSilence until (totalSamples - tailSilence)) {
                val rel = (i - leadSilence).toDouble() / activeLen.toDouble()
                val f0 = f0StartHz + (f0EndHz - f0StartHz) * rel
                // Smooth Tukey-like amplitude envelope
                val env = when {
                    rel < 0.08 -> rel / 0.08
                    rel > 0.92 -> (1.0 - rel) / 0.08
                    else -> 1.0
                }
                phase += 2.0 * PI * f0 / sampleRate
                // Speech-like rich harmonic stack (F0 + 2F0 + 3F0 + 4F0)
                val v = 0.55 * sin(phase) +
                    0.28 * sin(2.0 * phase) +
                    0.12 * sin(3.0 * phase) +
                    0.05 * sin(4.0 * phase)
                v * env * 0.55
            } else {
                0.0
            }
            val noisy = if (noiseStd > 0.0) signal + rng.nextGaussian() * noiseStd else signal
            pcm[i] = (noisy.coerceIn(-0.98, 0.98) * 32767.0).toInt().toShort()
        }

        val dataBytes = pcm.size * 2
        val bb = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray())
        bb.putInt(36 + dataBytes)
        bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray())
        bb.putInt(16)
        bb.putShort(1) // PCM
        bb.putShort(1) // mono
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray())
        bb.putInt(dataBytes)
        for (s in pcm) bb.putShort(s)
        target.writeBytes(bb.array())
    }

    private fun writeSilenceWav(target: File, sampleRate: Int = 16000, durationMs: Int = 350) {
        val totalSamples = (sampleRate * durationMs) / 1000
        val dataBytes = totalSamples * 2
        val bb = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray())
        bb.putInt(36 + dataBytes)
        bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray())
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(1)
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray())
        bb.putInt(dataBytes)
        repeat(totalSamples) { bb.putShort(0) }
        target.writeBytes(bb.array())
    }

    private fun runBaselineSequentialAnalyzeByGender(
        files: List<File>,
        gender: String
    ): Pair<Float, Float>? {
        val allVoicedPitches = mutableListOf<Float>()
        for (file in files) {
            val analysis = AcousticAnalyzer.analyzeByGender(
                file = file,
                speakerGender = gender,
                engineMode = AcousticEngineMode.CLASSIC
            )
            if (analysis != null && analysis.isValidVoiced && analysis.rawVoicedPitches.isNotEmpty()) {
                val raw = analysis.rawVoicedPitches
                val sIdx = (raw.size * 0.20f).toInt().coerceIn(0, raw.size - 1)
                val eIdx = (raw.size * 0.78f).toInt().coerceIn(sIdx, raw.size - 1)
                for (idx in sIdx..eIdx) {
                    val hz = raw[idx]
                    if (hz in 72f..480f) {
                        allVoicedPitches.add(hz)
                    }
                }
            }
        }
        return computeSpeakerPitchSpanFromPitches(allVoicedPitches, gender)
    }

    @Test
    fun benchmark40Wavs_parallelQuickPitchIsFasterWritesZeroAnalysisEntriesAndFlushesOnce() {
        val tempDir = Files.createTempDirectory("phonacq_pitch_bench40").toFile()
        try {
            // Create 40 multi-take voiced WAVs spanning a realistic female speaker range (~175..295 Hz)
            val wavs = List(40) { idx ->
                val f0Start = 175.0 + (idx % 10) * 11.0
                val f0End = (f0Start + if (idx % 2 == 0) 20.0 else -12.0).coerceIn(160.0, 310.0)
                File(tempDir, "word_${idx + 1}_speaker_7_${1700000000000L + idx * 1000L}.wav").also { f ->
                    writeHarmonicVoicedWav(f, f0StartHz = f0Start, f0EndHz = f0End, seed = 100L + idx)
                }
            }

            // Warm up JIT and dspExecutor on 2 scratch files before timed measurements
            val warmupDir = Files.createTempDirectory("phonacq_pitch_warmup").toFile()
            try {
                val warmupWavs = List(2) { idx ->
                    File(warmupDir, "warm_$idx.wav").also { writeHarmonicVoicedWav(it, 190.0, 210.0, seed = 10L + idx) }
                }
                runBaselineSequentialAnalyzeByGender(warmupWavs, "女")
                computeSpeakerPitchSpanFromFiles(warmupWavs, "女")
                AcousticFeatureDiskCache.awaitIdleForTest()
            } finally {
                AcousticFeatureDiskCache.deleteProjectCache(warmupDir)
                warmupDir.deleteRecursively()
            }

            // 1. Baseline: sequential analyzeByGender on 40 WAVs (median of 3 cold runs)
            val baselineTimesMs = mutableListOf<Double>()
            var baselineSpan: Pair<Float, Float>? = null
            var baselineFlushes = 0L
            repeat(3) {
                AcousticAnalyzer.clearCache()
                AcousticAnalyzer.resetTestStats()
                AcousticFeatureDiskCache.resetTestStats()
                AcousticFeatureDiskCache.deleteProjectCache(tempDir)

                val startNs = System.nanoTime()
                baselineSpan = runBaselineSequentialAnalyzeByGender(wavs, "女")
                AcousticFeatureDiskCache.awaitIdleForTest()
                baselineTimesMs.add((System.nanoTime() - startNs) / 1_000_000.0)
                baselineFlushes = AcousticFeatureDiskCache.diskFlushCountForTest.get()
                assertNotNull("Baseline span should be non-null", baselineSpan)
                assertEquals(40L, AcousticAnalyzer.analyzeByGenderCallCountForTest.get())
                assertEquals(40, AcousticFeatureDiskCache.analysisEntryCountForTest(tempDir))
            }
            val baselineColdMs = baselineTimesMs.sorted()[1]

            // 2. New path: parallel quick-pitch batch calibration on the same 40 WAVs (median of 3 cold runs)
            val parallelTimesMs = mutableListOf<Double>()
            var parallelSpan: Pair<Float, Float>? = null
            var parallelColdFlushes = 0L
            repeat(3) {
                AcousticAnalyzer.clearCache()
                AcousticAnalyzer.resetTestStats()
                AcousticFeatureDiskCache.resetTestStats()
                AcousticFeatureDiskCache.deleteProjectCache(tempDir)

                val startNs = System.nanoTime()
                parallelSpan = computeSpeakerPitchSpanFromFiles(wavs, "女")
                AcousticFeatureDiskCache.awaitIdleForTest()
                parallelTimesMs.add((System.nanoTime() - startNs) / 1_000_000.0)
                parallelColdFlushes = AcousticFeatureDiskCache.diskFlushCountForTest.get()

                assertNotNull("Parallel quick-pitch span should be non-null", parallelSpan)
                // Regression guard: calibration must NEVER call analyzeByGender
                assertEquals(
                    "Calibration must not invoke AcousticAnalyzer.analyzeByGender",
                    0L,
                    AcousticAnalyzer.analyzeByGenderCallCountForTest.get()
                )
                // Calibration must write zero uncalibrated AnalysisResult entries to memory or disk cache
                assertEquals(0, AcousticAnalyzer.analysisCacheSizeForTest())
                assertEquals(0, AcousticFeatureDiskCache.analysisEntryCountForTest(tempDir))
                // QuickPitch cache must hold all 40 entries and disk cache must flush exactly once for the project
                assertEquals(40, AcousticAnalyzer.quickPitchCacheSizeForTest())
                assertEquals(40, AcousticFeatureDiskCache.quickPitchEntryCountForTest(tempDir))
                assertEquals(1L, parallelColdFlushes)
            }
            val parallelColdMs = parallelTimesMs.sorted()[1]

            // 3. Warm-run second calibration pass (simulates scoped invalidation keeping quickPitchCache intact)
            AcousticAnalyzer.invalidatePitchCalibrationCaches()
            val parallelWarmStartNs = System.nanoTime()
            val warmSpan = computeSpeakerPitchSpanFromFiles(wavs, "女")
            val parallelWarmMs = (System.nanoTime() - parallelWarmStartNs) / 1_000_000.0
            AcousticFeatureDiskCache.awaitIdleForTest()
            val parallelWarmTotalFlushes = AcousticFeatureDiskCache.diskFlushCountForTest.get()

            assertEquals(parallelSpan, warmSpan)
            assertEquals(
                "Warm calibration pass with no new files should not trigger additional disk flushes",
                1L,
                parallelWarmTotalFlushes
            )

            // Pitch span equivalence with baseline
            assertTrue(
                "Expected parallel pLow (${parallelSpan!!.first}) close to baseline (${baselineSpan!!.first})",
                abs(parallelSpan.first - baselineSpan.first) <= 15f
            )
            assertTrue(
                "Expected parallel pHigh (${parallelSpan.second}) close to baseline (${baselineSpan.second})",
                abs(parallelSpan.second - baselineSpan.second) <= 15f
            )

            // Speedup check: parallel quick-pitch cold run should be strictly faster than sequential analyzeByGender
            println(
                "BENCHMARK_40_WAVS: baselineColdMs=%.1f baselineFlushes=%d | parallelColdMs=%.1f parallelColdFlushes=%d | parallelWarmMs=%.2f parallelWarmFlushes=%d | baselineSpan=%s parallelSpan=%s"
                    .format(
                        baselineColdMs,
                        baselineFlushes,
                        parallelColdMs,
                        parallelColdFlushes,
                        parallelWarmMs,
                        parallelWarmTotalFlushes - parallelColdFlushes,
                        baselineSpan,
                        parallelSpan
                    )
            )
            assertTrue(
                "Expected parallel quick-pitch cold run (${parallelColdMs}ms) to be faster than sequential analyzeByGender (${baselineColdMs}ms)",
                parallelColdMs < baselineColdMs
            )
        } finally {
            AcousticFeatureDiskCache.deleteProjectCache(tempDir)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun pitchSpanEquivalence_cleanAndNoisyFixturesMatchBaseline() {
        val tempDir = Files.createTempDirectory("phonacq_pitch_equiv").toFile()
        try {
            val cleanFiles = List(10) { idx ->
                val f0 = 105.0 + idx * 8.0 // 105..177 Hz male speaker
                File(tempDir, "clean_${idx}_speaker_3_${1700000100000L + idx}.wav").also {
                    writeHarmonicVoicedWav(it, f0StartHz = f0, f0EndHz = f0 + 6.0, noiseStd = 0.0, seed = 200L + idx)
                }
            }
            val noisyFiles = List(10) { idx ->
                val f0 = 105.0 + idx * 8.0
                File(tempDir, "noisy_${idx}_speaker_3_${1700000200000L + idx}.wav").also {
                    // Moderate background noise (SNR ~20 dB)
                    writeHarmonicVoicedWav(it, f0StartHz = f0, f0EndHz = f0 + 6.0, noiseStd = 0.025, seed = 300L + idx)
                }
            }

            val baselineClean = runBaselineSequentialAnalyzeByGender(cleanFiles, "男")
            val baselineNoisy = runBaselineSequentialAnalyzeByGender(noisyFiles, "男")

            AcousticAnalyzer.clearCache()
            AcousticAnalyzer.resetTestStats()
            AcousticFeatureDiskCache.deleteProjectCache(tempDir)

            val quickClean = computeSpeakerPitchSpanFromFiles(cleanFiles, "男")
            val quickNoisy = computeSpeakerPitchSpanFromFiles(noisyFiles, "男")

            assertNotNull(baselineClean)
            assertNotNull(baselineNoisy)
            assertNotNull(quickClean)
            assertNotNull(quickNoisy)
            assertEquals(0L, AcousticAnalyzer.analyzeByGenderCallCountForTest.get())

            assertTrue(
                "Clean pLow mismatch: quick=${quickClean!!.first}, baseline=${baselineClean!!.first}",
                abs(quickClean.first - baselineClean.first) <= 12f
            )
            assertTrue(
                "Clean pHigh mismatch: quick=${quickClean.second}, baseline=${baselineClean.second}",
                abs(quickClean.second - baselineClean.second) <= 12f
            )
            assertTrue(
                "Noisy pLow mismatch: quick=${quickNoisy!!.first}, baseline=${baselineNoisy!!.first}",
                abs(quickNoisy.first - baselineNoisy.first) <= 15f
            )
            assertTrue(
                "Noisy pHigh mismatch: quick=${quickNoisy.second}, baseline=${baselineNoisy.second}",
                abs(quickNoisy.second - baselineNoisy.second) <= 15f
            )
        } finally {
            AcousticFeatureDiskCache.deleteProjectCache(tempDir)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun calibrationMathPreservation_boundsMinimumFramesAndRegisterAnchoring() {
        // 1. Fewer than 8 valid voiced frames returns null
        assertNull(computeSpeakerPitchSpanFromPitches(listOf(120f, 130f, 140f, 150f, 160f, 170f, 180f), "男"))

        // 2. Values outside 72f..480f are filtered out before the >= 8 check
        val mostlyOutOfRange = listOf(40f, 55f, 71.9f, 480.1f, 600f, 120f, 130f, 140f, 150f, 160f, 170f, 180f)
        assertNull(computeSpeakerPitchSpanFromPitches(mostlyOutOfRange, "男"))

        // 3. Wide span (>= 0.168 log10) preserves exact P08..P92 without anchoring
        val widePitches = List(100) { idx -> 100f + idx * 2f } // 100..298 Hz
        val wideSpan = computeSpeakerPitchSpanFromPitches(widePitches, "女")
        assertNotNull(wideSpan)
        assertEquals(116f, wideSpan!!.first, 0.01f) // index 8 -> 116 Hz
        assertEquals(284f, wideSpan.second, 0.01f) // index 92 -> 284 Hz

        // 4. Narrow monotone span (< 0.168 log10) triggers identical register anchoring
        val narrowFemale = List(20) { 210f }
        val anchoredFemale = computeSpeakerPitchSpanFromPitches(narrowFemale, "女")
        assertNotNull(anchoredFemale)
        val expectedPLow = 210f
        val expectedPHigh = 235f // pLow + 25f
        val geoMean = kotlin.math.sqrt((expectedPLow * expectedPHigh).toDouble()).toFloat()
        val anchoredCenter = geoMean * 0.65f + 205f * 0.35f
        val halfSpanFactor = Math.pow(10.0, 0.168 / 2.0).toFloat()
        val expectedAnchoredLow = minOf(expectedPLow, anchoredCenter / halfSpanFactor).coerceAtLeast(60f)
        val expectedAnchoredHigh = maxOf(expectedPHigh, anchoredCenter * halfSpanFactor).coerceAtLeast(expectedAnchoredLow + 38f)
        assertEquals(expectedAnchoredLow, anchoredFemale!!.first, 0.01f)
        assertEquals(expectedAnchoredHigh, anchoredFemale.second, 0.01f)
        assertTrue(log10(anchoredFemale.second.toDouble() / anchoredFemale.first.toDouble()) >= 0.1679)
        assertTrue(anchoredFemale.first >= 60f)
        assertTrue(anchoredFemale.second >= anchoredFemale.first + 25f)

        // 5. Low edge boundary (72 Hz monotone male) enforces pLow >= 60f and pHigh >= pLow + 38f
        val lowMale = List(12) { 72f }
        val anchoredLowMale = computeSpeakerPitchSpanFromPitches(lowMale, "男")
        assertNotNull(anchoredLowMale)
        assertTrue(anchoredLowMale!!.first >= 60f)
        assertTrue(anchoredLowMale.second >= anchoredLowMale.first + 38f)
    }

    @Test
    fun calibrationReturnsNullOnUnvoicedSilenceWavsAndFlushesOncePerDistinctProjectDir() {
        val dirA = Files.createTempDirectory("phonacq_projA").toFile()
        val dirB = Files.createTempDirectory("phonacq_projB").toFile()
        try {
            // Unvoiced silence WAVs -> fewer than 8 voiced frames -> returns null
            val silentWavs = List(4) { idx ->
                File(dirA, "silent_${idx}.wav").also { writeSilenceWav(it) }
            }
            assertNull(computeSpeakerPitchSpanFromFiles(silentWavs, "男"))

            // Multi-project batch with >40 candidate files (uniform sampling caps at 40, flushes once per dir)
            AcousticAnalyzer.clearCache()
            AcousticAnalyzer.resetTestStats()
            AcousticFeatureDiskCache.resetTestStats()
            AcousticFeatureDiskCache.deleteProjectCache(dirA)
            AcousticFeatureDiskCache.deleteProjectCache(dirB)

            val multiProjFiles = mutableListOf<File>()
            for (i in 0 until 25) {
                multiProjFiles.add(
                    File(dirA, "a_${i}_speaker_9_${1700000300000L + i}.wav").also {
                        writeHarmonicVoicedWav(it, f0StartHz = 120.0 + i * 2.0, f0EndHz = 135.0 + i * 2.0, seed = 400L + i)
                    }
                )
            }
            for (i in 0 until 25) {
                multiProjFiles.add(
                    File(dirB, "b_${i}_speaker_9_${1700000400000L + i}.wav").also {
                        writeHarmonicVoicedWav(it, f0StartHz = 140.0 + i * 2.0, f0EndHz = 155.0 + i * 2.0, seed = 500L + i)
                    }
                )
            }

            val span = computeSpeakerPitchSpanFromFiles(multiProjFiles, "男")
            AcousticFeatureDiskCache.awaitIdleForTest()

            assertNotNull(span)
            assertEquals(0L, AcousticAnalyzer.analyzeByGenderCallCountForTest.get())
            // Exactly 40 sampled files cached across both projects
            assertEquals(40, AcousticAnalyzer.quickPitchCacheSizeForTest())
            // Exactly 2 disk flushes: once for dirA and once for dirB
            assertEquals(2L, AcousticFeatureDiskCache.diskFlushCountForTest.get())
        } finally {
            AcousticFeatureDiskCache.deleteProjectCache(dirA)
            AcousticFeatureDiskCache.deleteProjectCache(dirB)
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }
}
