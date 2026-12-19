package com.example.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests verifying FFT-based normalized cross-correlation pitch extraction in
 * [FormantTrajectoryAndSpectrogramExtractor.extractWidebandSpectrogram]:
 * 1. F0 accuracy across 16 kHz, 48 kHz, 96 kHz, and 192 kHz on synthetic voiced tones
 *    (including non-integer lag frequencies refined via 3-point parabolic interpolation).
 * 2. Edge-case safety on short clips and unvoiced/silent signals.
 * 3. Near-linear latency scaling from 48 kHz to 96 kHz (eliminating O(P * fs^2) blowup).
 */
class SpectrogramFftPitchTest {

    private fun synthesizeVoicedTone(
        sampleRate: Int,
        durationSec: Double,
        f0Hz: Double,
        leadSilenceSec: Double = 0.15,
        tailSilenceSec: Double = 0.15
    ): FloatArray {
        val totalSamples = (sampleRate * durationSec).toInt()
        val leadSamples = (sampleRate * leadSilenceSec).toInt()
        val tailStart = (totalSamples - (sampleRate * tailSilenceSec).toInt()).coerceAtLeast(leadSamples)
        val fadeSamples = (sampleRate * 0.02).toInt().coerceAtLeast(1)
        val nyquist = sampleRate * 0.45

        return FloatArray(totalSamples) { i ->
            // Low-level room floor (> 1.5e-4f) so block-RMS floor estimation sees silence blocks
            val floor = (0.0008 * sin(2.0 * PI * 60.0 * i / sampleRate)).toFloat()
            if (i < leadSamples || i >= tailStart) {
                floor
            } else {
                val envIn = ((i - leadSamples).toDouble() / fadeSamples).coerceIn(0.0, 1.0)
                val envOut = ((tailStart - i).toDouble() / fadeSamples).coerceIn(0.0, 1.0)
                val env = minOf(envIn, envOut)
                val t = i.toDouble() / sampleRate.toDouble()
                var s = 0.0
                // Fundamental + harmonics simulating a voiced vowel
                val amps = doubleArrayOf(0.55, 0.30, 0.18, 0.10, 0.06)
                for (h in amps.indices) {
                    val freq = f0Hz * (h + 1)
                    if (freq < nyquist) {
                        s += amps[h] * sin(2.0 * PI * freq * t)
                    }
                }
                (s * env * 0.5).toFloat() + floor
            }
        }
    }

    @Test
    fun extractWidebandSpectrogram_f0AccuracyAcrossSampleRates() {
        val cases = listOf(
            Triple(16_000, 145.3, "男"),
            Triple(16_000, 223.7, "女"),
            Triple(48_000, 145.3, "男"),
            Triple(48_000, 223.7, "女"),
            Triple(96_000, 145.3, "男"),
            Triple(96_000, 223.7, "女"),
            Triple(192_000, 145.3, "男"),
            Triple(192_000, 223.7, "女")
        )

        for ((sr, targetF0, gender) in cases) {
            val pcm = synthesizeVoicedTone(sampleRate = sr, durationSec = 0.8, f0Hz = targetF0)
            val spec = FormantTrajectoryAndSpectrogramExtractor.extractWidebandSpectrogram(
                pcm = RawFieldPcm(pcm),
                sampleRate = sr,
                speakerGender = gender,
                pitchRange = null
            )
            assertNotNull("Spectrogram should not be null at ${sr}Hz", spec)
            val voiced = spec!!.pitchTrackHz.filter { it > 0f }.sorted()
            assertTrue(
                "Expected >= 25 voiced pitch points at ${sr}Hz (f0=$targetF0), got ${voiced.size}",
                voiced.size >= 25
            )
            val medianF0 = voiced[voiced.size / 2].toDouble()
            val errHz = abs(medianF0 - targetF0)
            assertTrue(
                "Median F0 at ${sr}Hz ($gender) expected $targetF0 Hz +/- 2.0 Hz, got $medianF0 Hz (err=$errHz Hz)",
                errHz <= 2.0
            )
            assertTrue(
                "All pitch track values must be finite at ${sr}Hz",
                spec.pitchTrackHz.all { it.isFinite() }
            )
        }
    }

    @Test
    fun extractWidebandSpectrogram_shortClipAndSilence_safeWithoutOutOfBoundsOrNaN() {
        // Short clip right above the 512-sample minimum where start + acfWin + maxLag >= pcm.size
        val shortPcm = FloatArray(600) { idx ->
            (0.2 * sin(2.0 * PI * 180.0 * idx / 48_000.0)).toFloat()
        }
        val shortSpec = FormantTrajectoryAndSpectrogramExtractor.extractWidebandSpectrogram(
            pcm = RawFieldPcm(shortPcm),
            sampleRate = 48_000,
            speakerGender = "男",
            pitchRange = null
        )
        assertNotNull(shortSpec)
        assertTrue(shortSpec!!.pitchTrackHz.all { it.isFinite() && it == 0f })

        // Pure silence should yield no voiced frames and no NaN
        val silentPcm = FloatArray(48_000)
        val silentSpec = FormantTrajectoryAndSpectrogramExtractor.extractWidebandSpectrogram(
            pcm = RawFieldPcm(silentPcm),
            sampleRate = 48_000,
            speakerGender = "女",
            pitchRange = null
        )
        assertNotNull(silentSpec)
        assertTrue(silentSpec!!.pitchTrackHz.all { it.isFinite() && it == 0f })
    }

    @Test
    fun extractWidebandSpectrogram_96kHzLatencyScalesNearLinearlyRelativeTo48kHz() {
        val pcm48 = synthesizeVoicedTone(sampleRate = 48_000, durationSec = 1.5, f0Hz = 165.0)
        val pcm96 = synthesizeVoicedTone(sampleRate = 96_000, durationSec = 1.5, f0Hz = 165.0)

        fun measureMedianMs(pcm: FloatArray, sr: Int, warmup: Int = 5, runs: Int = 15): Double {
            repeat(warmup) {
                val res = FormantTrajectoryAndSpectrogramExtractor.extractWidebandSpectrogram(
                    pcm = RawFieldPcm(pcm),
                    sampleRate = sr,
                    speakerGender = "男",
                    pitchRange = null
                )
                assertNotNull(res)
            }
            val timesMs = DoubleArray(runs)
            for (r in 0 until runs) {
                val t0 = System.nanoTime()
                val res = FormantTrajectoryAndSpectrogramExtractor.extractWidebandSpectrogram(
                    pcm = RawFieldPcm(pcm),
                    sampleRate = sr,
                    speakerGender = "男",
                    pitchRange = null
                )
                val t1 = System.nanoTime()
                assertNotNull(res)
                val voicedCount = res!!.pitchTrackHz.count { it > 0f }
                assertTrue("Expected voiced pitch frames at ${sr}Hz, got $voicedCount", voicedCount >= 25)
                timesMs[r] = (t1 - t0) / 1_000_000.0
            }
            timesMs.sort()
            return timesMs[timesMs.size / 2]
        }

        val med48Ms = measureMedianMs(pcm48, 48_000)
        val med96Ms = measureMedianMs(pcm96, 96_000)
        val ratio = med96Ms / med48Ms.coerceAtLeast(0.01)

        println(
            "SpectrogramFftPitchTest benchmark: 48kHz median=${"%.2f".format(med48Ms)}ms, " +
                "96kHz median=${"%.2f".format(med96Ms)}ms, ratio=${"%.2f".format(ratio)}x"
        )

        // O(P * fs log fs) scaling should stay near-linear (~1.2x - 2.3x), well below quadratic 4x
        assertTrue(
            "Expected 96kHz/48kHz median latency ratio <= 3.0x (near-linear), got ${"%.2f".format(ratio)}x " +
                "(48kHz=${"%.2f".format(med48Ms)}ms, 96kHz=${"%.2f".format(med96Ms)}ms)",
            ratio <= 3.0
        )
    }
}
