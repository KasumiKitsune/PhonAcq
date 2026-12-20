package com.example.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for bounded Blackman-sinc FIR and 65-phase polyphase filter table caching
 * in [FormantTrajectoryAndSpectrogramExtractor.resampleForLpc]:
 * 1. Bit-exactness between cold and cached outputs across 16, 44.1, 48, and 96 kHz
 *    for 10000.0 Hz and 11025.0 Hz LPC targets.
 * 2. Cache reuse, clearCache() reset, 64-entry cap enforcement, and invalid-input guards.
 * 3. Repeatable microbenchmark comparing 2,000 uncached vs cached calls on 16 kHz 150 ms slices.
 */
class LpcResamplerFilterCacheTest {

    @Before
    fun setUp() {
        FormantTrajectoryAndSpectrogramExtractor.clearCache()
    }

    @After
    fun tearDown() {
        FormantTrajectoryAndSpectrogramExtractor.clearCache()
    }

    private fun synthesizeVowelSlice(sampleRate: Int, durationSec: Double): FloatArray {
        val n = (sampleRate * durationSec).toInt().coerceAtLeast(1)
        return FloatArray(n) { i ->
            val t = i.toDouble() / sampleRate.toDouble()
            val s = 0.45 * sin(2.0 * PI * 180.0 * t) +
                0.30 * sin(2.0 * PI * 720.0 * t + 0.3) +
                0.20 * cos(2.0 * PI * 1250.0 * t + 0.7) +
                0.10 * sin(2.0 * PI * 2650.0 * t + 1.1)
            s.toFloat()
        }
    }

    private fun assertBitExactBuffer(
        label: String,
        expected: FormantTrajectoryAndSpectrogramExtractor.ResampledLpcBuffer,
        actual: FormantTrajectoryAndSpectrogramExtractor.ResampledLpcBuffer
    ) {
        assertEquals("$label: fsLpc bits mismatch", expected.fsLpc.toRawBits(), actual.fsLpc.toRawBits())
        assertEquals("$label: stepSamples bits mismatch", expected.stepSamples.toRawBits(), actual.stepSamples.toRawBits())
        assertEquals("$label: sample length mismatch", expected.samples.size, actual.samples.size)
        for (i in expected.samples.indices) {
            assertEquals(
                "$label: sample[$i] bits mismatch",
                expected.samples[i].toRawBits(),
                actual.samples[i].toRawBits()
            )
        }
    }

    @Test
    fun resampleForLpc_coldVsCached_bitExactAcrossSampleRatesAndTargets() {
        val sampleRates = intArrayOf(16_000, 44_100, 48_000, 96_000)
        val targets = doubleArrayOf(10_000.0, 11_025.0)

        for (sr in sampleRates) {
            val pcm = synthesizeVowelSlice(sampleRate = sr, durationSec = 0.15)
            val startIdx = (sr * 0.01).toInt()
            val endIdx = pcm.size - (sr * 0.01).toInt()

            for (targetFs in targets) {
                FormantTrajectoryAndSpectrogramExtractor.clearCache()
                val cold = FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(
                    pcm = pcm,
                    startIdx = startIdx,
                    endIdx = endIdx,
                    sampleRate = sr,
                    targetFs = targetFs
                )
                assertTrue("Expected non-empty resampled output for sr=$sr targetFs=$targetFs", cold.samples.isNotEmpty())

                val cached = FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(
                    pcm = pcm,
                    startIdx = startIdx,
                    endIdx = endIdx,
                    sampleRate = sr,
                    targetFs = targetFs
                )
                assertBitExactBuffer("sr=$sr targetFs=$targetFs", cold, cached)
            }
        }
    }

    @Test
    fun resampleForLpc_reusesCachedFilterTablesAndRespects64EntryCap() {
        // 1. Verify polyphase cache reuse (16 kHz -> 10 kHz)
        val pcm16k = synthesizeVowelSlice(sampleRate = 16_000, durationSec = 0.15)
        FormantTrajectoryAndSpectrogramExtractor.clearCache()
        assertEquals(0, FormantTrajectoryAndSpectrogramExtractor.resamplerPolyphaseCacheSize())
        assertEquals(0, FormantTrajectoryAndSpectrogramExtractor.resamplerFirCacheSize())

        FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(pcm16k, 0, pcm16k.size, 16_000, 10_000.0)
        assertEquals(1, FormantTrajectoryAndSpectrogramExtractor.resamplerPolyphaseCacheSize())
        val polyIdFirst = FormantTrajectoryAndSpectrogramExtractor.resamplerPolyphaseIdentityHash(16_000, 10_000.0)
        assertNotNull("Expected polyphase table to be cached", polyIdFirst)

        repeat(10) {
            FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(pcm16k, 0, pcm16k.size, 16_000, 10_000.0)
        }
        assertEquals(1, FormantTrajectoryAndSpectrogramExtractor.resamplerPolyphaseCacheSize())
        assertEquals(
            polyIdFirst,
            FormantTrajectoryAndSpectrogramExtractor.resamplerPolyphaseIdentityHash(16_000, 10_000.0)
        )

        // 2. Verify integer-decimation FIR cache reuse (48 kHz -> 10 kHz => decimation=4, firTaps=25)
        val pcm48k = synthesizeVowelSlice(sampleRate = 48_000, durationSec = 0.15)
        FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(pcm48k, 0, pcm48k.size, 48_000, 10_000.0)
        val expectedDec = floor(48_000.0 / 10_000.0).toInt().coerceIn(1, 20)
        val expectedTaps = (expectedDec * 6 + 1).coerceIn(21, 101)
        assertEquals(1, FormantTrajectoryAndSpectrogramExtractor.resamplerFirCacheSize())
        val firIdFirst = FormantTrajectoryAndSpectrogramExtractor.resamplerFirIdentityHash(expectedDec, expectedTaps)
        assertNotNull("Expected FIR array to be cached", firIdFirst)

        repeat(10) {
            FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(pcm48k, 0, pcm48k.size, 48_000, 10_000.0)
        }
        assertEquals(1, FormantTrajectoryAndSpectrogramExtractor.resamplerFirCacheSize())
        assertEquals(
            firIdFirst,
            FormantTrajectoryAndSpectrogramExtractor.resamplerFirIdentityHash(expectedDec, expectedTaps)
        )

        // 3. Verify clearCache() empties both caches
        FormantTrajectoryAndSpectrogramExtractor.clearCache()
        assertEquals(0, FormantTrajectoryAndSpectrogramExtractor.resamplerFirCacheSize())
        assertEquals(0, FormantTrajectoryAndSpectrogramExtractor.resamplerPolyphaseCacheSize())

        // 4. Verify 64-entry cap on polyphase cache
        for (i in 0 until 80) {
            val targetFs = 9_000.0 + i * 25.0
            val res = FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(pcm16k, 0, pcm16k.size, 16_000, targetFs)
            assertTrue("Expected non-empty output even after cache is full (i=$i)", res.samples.isNotEmpty())
        }
        assertEquals(64, FormantTrajectoryAndSpectrogramExtractor.resamplerPolyphaseCacheSize())

        // 5. Verify 64-entry cap on FIR cache
        FormantTrajectoryAndSpectrogramExtractor.clearCache()
        for (i in 0 until 80) {
            val decimation = 2 + (i % 10)
            val numTaps = 21 + i * 2
            FormantTrajectoryAndSpectrogramExtractor.warmBlackmanSincFilterCacheForTest(decimation, numTaps)
        }
        assertEquals(64, FormantTrajectoryAndSpectrogramExtractor.resamplerFirCacheSize())
    }

    @Test
    fun resampleForLpc_invalidSampleRateOrTargetFs_neverEntersCache() {
        val pcm = synthesizeVowelSlice(sampleRate = 16_000, durationSec = 0.05)
        val invalidPairs = listOf(
            0 to 10_000.0,
            -16_000 to 10_000.0,
            16_000 to 0.0,
            16_000 to -10_000.0,
            16_000 to Double.NaN,
            16_000 to Double.POSITIVE_INFINITY,
            16_000 to Double.NEGATIVE_INFINITY
        )

        FormantTrajectoryAndSpectrogramExtractor.clearCache()
        for ((sr, targetFs) in invalidPairs) {
            val res = FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(pcm, 0, pcm.size, sr, targetFs)
            assertEquals("Expected empty buffer for invalid sr=$sr targetFs=$targetFs", 0, res.samples.size)
        }
        assertEquals(0, FormantTrajectoryAndSpectrogramExtractor.resamplerFirCacheSize())
        assertEquals(0, FormantTrajectoryAndSpectrogramExtractor.resamplerPolyphaseCacheSize())
    }

    data class BenchmarkResult(
        val iterations: Int,
        val uncachedNanos: Long,
        val cachedNanos: Long
    ) {
        val speedup: Double
            get() = if (cachedNanos > 0L) uncachedNanos.toDouble() / cachedNanos.toDouble() else Double.POSITIVE_INFINITY
    }

    /**
     * Repeatable microbenchmark timing [iterations] calls to [FormantTrajectoryAndSpectrogramExtractor.resampleForLpc]
     * on a 16 kHz 150 ms syllable slice (2,400 samples) before (cold/rebuilt each call) and after caching.
     */
    fun benchmarkResampleForLpc16kSyllable(iterations: Int = 2_000, targetFs: Double = 10_000.0): BenchmarkResult {
        val pcm = synthesizeVowelSlice(sampleRate = 16_000, durationSec = 0.15)
        // Short JIT warmup
        repeat(50) {
            FormantTrajectoryAndSpectrogramExtractor.clearCache()
            FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(pcm, 0, pcm.size, 16_000, targetFs)
        }
        repeat(50) {
            FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(pcm, 0, pcm.size, 16_000, targetFs)
        }

        // Measure uncached (cold filter rebuild on every call)
        var uncachedChecksum = 0.0
        val uncachedStart = System.nanoTime()
        repeat(iterations) {
            FormantTrajectoryAndSpectrogramExtractor.clearCache()
            val out = FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(pcm, 0, pcm.size, 16_000, targetFs)
            uncachedChecksum += out.samples[0]
        }
        val uncachedNanos = System.nanoTime() - uncachedStart

        // Measure cached (warm once, then reuse polyphase table across all calls)
        FormantTrajectoryAndSpectrogramExtractor.clearCache()
        FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(pcm, 0, pcm.size, 16_000, targetFs)
        var cachedChecksum = 0.0
        val cachedStart = System.nanoTime()
        repeat(iterations) {
            val out = FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(pcm, 0, pcm.size, 16_000, targetFs)
            cachedChecksum += out.samples[0]
        }
        val cachedNanos = System.nanoTime() - cachedStart

        assertEquals(
            "Checksums must match bit-for-bit between uncached and cached benchmark loops",
            uncachedChecksum.toRawBits(),
            cachedChecksum.toRawBits()
        )
        return BenchmarkResult(iterations = iterations, uncachedNanos = uncachedNanos, cachedNanos = cachedNanos)
    }

    @Test
    fun resampleForLpc_microbenchmark2000Calls16k150ms_cachedFasterThanUncached() {
        val result = benchmarkResampleForLpc16kSyllable(iterations = 2_000, targetFs = 10_000.0)
        val uncachedMs = result.uncachedNanos / 1_000_000.0
        val cachedMs = result.cachedNanos / 1_000_000.0
        println(
            "resampleForLpc 16kHz 150ms x ${result.iterations}: " +
                "uncached=${"%.2f".format(uncachedMs)}ms, " +
                "cached=${"%.2f".format(cachedMs)}ms, " +
                "speedup=${"%.2f".format(result.speedup)}x"
        )
        assertTrue(
            "Expected cached loop (${"%.2f".format(cachedMs)}ms) to be faster than uncached (${"%.2f".format(uncachedMs)}ms)",
            result.cachedNanos < result.uncachedNanos
        )
    }
}
