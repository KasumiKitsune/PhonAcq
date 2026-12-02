package com.example.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Unit & native-bridge tests for Phase 2 contracts:
 * - Type-safe non-destructive PCM isolation (`RawFieldPcm`, `AuxDenoisedPcm`, `NeuralPitchTrack`)
 * - Compact flat-array `SwiftF0` wire codec & version capability negotiation
 * - Live `tg_jni` native DLL smoke when present (SwiftF0 220 Hz / 55 Hz low-F0 + nnnoiseless 48k/44.1k + streaming handle)
 */
class Phase2NativeBridgeTest {

    @Test
    fun rawFieldPcmAndAuxDenoisedPcmPreserveDistinctTypesAndMetadata() {
        val rawSamples = floatArrayOf(0.1f, -0.2f, 0.3f)
        val raw = RawFieldPcm(rawSamples)
        assertEquals(3, raw.samples.size)
        assertEquals(0.1f, raw.samples[0], 1e-6f)

        val aux = AuxDenoisedPcm(samples = floatArrayOf(0.05f, -0.1f, 0.15f), sourceSnrDb = 8.5f)
        assertEquals(8.5f, aux.sourceSnrDb, 1e-6f)
        assertEquals("rnnoise-0.5.2", aux.engineTag)
        assertEquals(3, aux.samples.size)
    }

    @Test
    fun versionCapabilityDecoderHandlesPhase2AndLegacyPayloads() {
        val phase2Json =
            """{"ok":true,"crateName":"tg-jni","version":"0.2.1","hasSwiftF0":true,"hasDenoiser":true,"swiftF0ModelTag":"swift-f0-v0.3.0-fp16"}"""
        val caps = AcousticAlignJsonCodec.decodeVersionCapabilities(phase2Json)
        assertTrue(caps.loaded)
        assertTrue(caps.hasSwiftF0)
        assertTrue(caps.hasDenoiser)
        assertEquals("swift-f0-v0.3.0-fp16", caps.swiftF0ModelTag)

        // Older native library without Phase 2 fields must gracefully report false without crashing
        val legacyJson = """{"ok":true,"crateName":"tg-jni","version":"0.2.1","vadModelTag":"tgrid-vad-1.0"}"""
        val legacyCaps = AcousticAlignJsonCodec.decodeVersionCapabilities(legacyJson)
        assertTrue(legacyCaps.loaded)
        assertFalse(legacyCaps.hasSwiftF0)
        assertFalse(legacyCaps.hasDenoiser)
        assertEquals("", legacyCaps.swiftF0ModelTag)

        val invalidCaps = AcousticAlignJsonCodec.decodeVersionCapabilities("""{"ok":false,"error":"oops"}""")
        assertFalse(invalidCaps.loaded)
        assertFalse(invalidCaps.hasSwiftF0)
        assertFalse(invalidCaps.hasDenoiser)
    }

    @Test
    fun swiftF0FlatWireDecoderParsesFramesAndRejectsMalformedPayloads() {
        val flat = floatArrayOf(0.016f, 0.0f, 120.5f, 0.92f, 121.0f, 0.95f, 52.3f, 0.81f)
        val track = AcousticAlignJsonCodec.decodeSwiftF0Flat(
            flat = flat,
            startOffsetSec = 0.25,
            modelTag = "swift-f0-v0.3.0-fp16"
        )
        assertNotNull(track)
        track!!
        assertEquals(0.016, track.hopSec, 1e-9)
        assertEquals(0.25, track.startOffsetSec, 1e-9)
        assertEquals(3, track.numFrames)
        assertEquals(0.25 + 2 * 0.016, track.frameTimeSec(2), 1e-9)
        assertEquals(120.5f, track.f0Hz[0], 1e-5f)
        assertEquals(0.92f, track.confidence[0], 1e-5f)
        assertEquals(52.3f, track.f0Hz[2], 1e-5f)
        assertEquals("swift-f0-v0.3.0-fp16", track.modelTag)

        // Equality uses array contents
        val same = track.copy(f0Hz = track.f0Hz.copyOf(), confidence = track.confidence.copyOf())
        assertEquals(track, same)
        assertEquals(track.hashCode(), same.hashCode())

        // Malformed payloads rejected cleanly
        assertNull(AcousticAlignJsonCodec.decodeSwiftF0Flat(null, 0.0, "tag"))
        assertNull(AcousticAlignJsonCodec.decodeSwiftF0Flat(floatArrayOf(0.016f, 0.0f), 0.0, "tag"))
        assertNull(AcousticAlignJsonCodec.decodeSwiftF0Flat(floatArrayOf(0.016f, 0.0f, 100f), 0.0, "tag"))
        assertNull(AcousticAlignJsonCodec.decodeSwiftF0Flat(floatArrayOf(0.0f, 0.0f, 100f, 0.9f), 0.0, "tag"))
    }

    @Test
    fun bridgeGracefullyGuardsInvalidArgumentsAndRunsNativeSmokeWhenAvailable() {
        // Invalid argument guards must never throw regardless of native availability
        assertNull(AcousticAlignPlatformBridge.estimatePitchSwiftF0(FloatArray(0), 16000))
        assertNull(AcousticAlignPlatformBridge.estimatePitchSwiftF0(FloatArray(256), 1000))
        assertNull(AcousticAlignPlatformBridge.denoiseAuxPcm(FloatArray(0), 48000))
        assertNull(AcousticAlignPlatformBridge.denoiseAuxPcm(FloatArray(480), 1000))
        assertNull(AcousticAlignPlatformBridge.processDenoiseFrame48k(0L, FloatArray(480)))
        assertNull(AcousticAlignPlatformBridge.processDenoiseFrame48k(-1L, FloatArray(480)))
        AcousticAlignPlatformBridge.destroyDenoiseStream48k(0L)
        AcousticAlignPlatformBridge.destroyDenoiseStream48k(-7L)

        if (!AcousticAlignPlatformBridge.isAvailable()) {
            assertFalse(AcousticAlignPlatformBridge.hasSwiftF0())
            assertFalse(AcousticAlignPlatformBridge.hasDenoiser())
            assertEquals(0L, AcousticAlignPlatformBridge.createDenoiseStream48k())
            return
        }

        // Native tg_jni is loaded (e.g. Desktop JVM / native test runner): verify full Phase 2 round-trip!
        assertTrue(AcousticAlignPlatformBridge.hasSwiftF0())
        assertTrue(AcousticAlignPlatformBridge.hasDenoiser())

        // 1. SwiftF0 on 16 kHz 180 Hz tone & low-frequency 56 Hz creaky harmonic train
        val sr16 = 16000
        val tone180 = FloatArray(sr16 / 2) { i ->
            val t = i.toDouble() / sr16
            (0.45 * sin(2.0 * PI * 180.0 * t) +
                0.25 * sin(2.0 * PI * 360.0 * t) +
                0.12 * sin(2.0 * PI * 540.0 * t)).toFloat()
        }
        val track180 = AcousticAlignPlatformBridge.estimatePitchSwiftF0(tone180, sr16, startOffsetSec = 0.1)
        assertNotNull(track180)
        track180!!
        assertEquals(0.016, track180.hopSec, 1e-6)
        assertEquals(0.1, track180.startOffsetSec, 1e-6)
        assertTrue(track180.numFrames >= 25)
        for (f in 5 until track180.numFrames - 5) {
            assertTrue("frame $f f0=${track180.f0Hz[f]}", abs(track180.f0Hz[f] - 180f) < 3f)
            assertTrue("frame $f conf=${track180.confidence[f]}", track180.confidence[f] > 0.85f)
        }

        val low56 = FloatArray(sr16 / 2) { i ->
            val t = i.toDouble() / sr16
            var acc = 0.0
            for (k in 1..9) acc += (0.35 / k) * sin(2.0 * PI * 56.0 * k * t)
            acc.toFloat()
        }
        val track56 = AcousticAlignPlatformBridge.estimatePitchSwiftF0(low56, sr16)
        assertNotNull(track56)
        track56!!
        for (f in 5 until track56.numFrames - 5) {
            assertTrue("low56 frame $f f0=${track56.f0Hz[f]}", abs(track56.f0Hz[f] - 56f) < 2.5f)
            assertTrue("low56 frame $f conf=${track56.confidence[f]}", track56.confidence[f] > 0.80f)
        }

        // 2. Non-destructive offline denoise at 44.1 kHz
        val sr44 = 44100
        val n44 = (sr44 * 1.1).toInt()
        var lcg = 0x5A5A5A5A
        var lpNoise = 0.0
        val alpha = 1.0 - exp(-2.0 * PI * 1500.0 / sr44)
        val noiseGain = 0.042 / sqrt(alpha)
        val noisy44 = FloatArray(n44) { i ->
            lcg = lcg * 1664525 + 1013904223
            val u1 = ((lcg ushr 1).toDouble() / Int.MAX_VALUE) * 2.0 - 1.0
            lcg = lcg * 1664525 + 1013904223
            val u2 = ((lcg ushr 1).toDouble() / Int.MAX_VALUE) * 2.0 - 1.0
            lpNoise = (1.0 - alpha) * lpNoise + alpha * (noiseGain * (u1 + u2))
            val speech = if (i in (sr44 * 0.35).toInt() until (sr44 * 0.85).toInt()) {
                val t = i.toDouble() / sr44
                var acc = 0.0
                for (h in 1..18) {
                    val freq = 145.0 * h
                    val g = exp(-((freq - 650.0) / 260.0) * ((freq - 650.0) / 260.0)) +
                        0.65 * exp(-((freq - 1450.0) / 360.0) * ((freq - 1450.0) / 360.0)) +
                        0.35 * exp(-((freq - 2600.0) / 480.0) * ((freq - 2600.0) / 480.0))
                    acc += (0.18 + g) / Math.pow(h.toDouble(), 0.7) * sin(2.0 * PI * freq * t)
                }
                0.14 * acc
            } else {
                0.0
            }
            (speech + lpNoise).toFloat().coerceIn(-1f, 1f)
        }
        val denoised44 = AcousticAlignPlatformBridge.denoiseAuxPcm(noisy44, sr44)
        assertNotNull(denoised44)
        denoised44!!
        assertEquals(noisy44.size, denoised44.size)
        val snrIn = computeSnrDb(noisy44, sr44)
        val snrOut = computeSnrDb(denoised44, sr44)
        assertTrue("Expected SNR gain at 44.1kHz: in=$snrIn -> out=$snrOut", snrOut > snrIn + 3.0)

        // 3. Streaming 48 kHz handle create -> process -> destroy
        val handle = AcousticAlignPlatformBridge.createDenoiseStream48k()
        assertTrue("Expected non-zero stream handle", handle > 0L)
        assertNull(AcousticAlignPlatformBridge.processDenoiseFrame48k(handle, FloatArray(160)))
        val outFrame = AcousticAlignPlatformBridge.processDenoiseFrame48k(handle, FloatArray(480) { 0.01f })
        assertNotNull(outFrame)
        assertEquals(480, outFrame!!.size)
        AcousticAlignPlatformBridge.destroyDenoiseStream48k(handle)
    }

    private fun computeSnrDb(pcm: FloatArray, sr: Int): Double {
        fun rms(from: Int, to: Int): Double {
            var sum = 0.0
            for (i in from until to) sum += pcm[i].toDouble() * pcm[i].toDouble()
            return sqrt(sum / (to - from).coerceAtLeast(1))
        }
        val nRms = rms((sr * 0.12).toInt(), (sr * 0.30).toInt()).coerceAtLeast(1e-9)
        val sRms = rms((sr * 0.42).toInt(), (sr * 0.78).toInt()).coerceAtLeast(1e-9)
        return 20.0 * log10(sRms / nRms)
    }
}
