package com.example.audio

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Unit tests for Phase 2 Direction 2 (SwiftF0 gated joint-Viterbi F0 fusion) and
 * Direction 3 Phase 3 (non-destructive in-memory AuxiliaryDenoiser high-noise F0 recovery).
 */
class AcousticNeuralF0FusionTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("phonacq_neural_f0_fusion_test").toFile()
        AcousticAnalyzer.defaultEngineMode = AcousticEngineMode.AUTO
        AcousticAnalyzer.testSmartEngineOverride = null
        AcousticAnalyzer.testSwiftF0Provider = null
        AuxiliaryDenoiser.testBackendOverride = null
        AcousticAnalyzer.clearCache()
    }

    @After
    fun tearDown() {
        AcousticAnalyzer.defaultEngineMode = AcousticEngineMode.AUTO
        AcousticAnalyzer.testSmartEngineOverride = null
        AcousticAnalyzer.testSwiftF0Provider = null
        AuxiliaryDenoiser.testBackendOverride = null
        AcousticAnalyzer.clearCache()
        tempDir.deleteRecursively()
    }

    private fun synthesizeVowel(
        durMs: Int,
        sampleRate: Int = 16000,
        f0At: (Double) -> Double,
        f1Hz: Double = 720.0,
        f2Hz: Double = 1280.0,
        f3Hz: Double = 2750.0,
        ampScale: Double = 0.65
    ): FloatArray {
        val n = (sampleRate * durMs) / 1000
        val raw = DoubleArray(n)
        var phase = 0.0
        var y1_1 = 0.0; var y1_2 = 0.0
        var y2_1 = 0.0; var y2_2 = 0.0
        var y3_1 = 0.0; var y3_2 = 0.0
        var prevSrc = 0.0
        val fade = ((sampleRate * 12) / 1000).coerceAtLeast(1)

        val r1 = exp(-PI * 75.0 / sampleRate)
        val a1_1 = 2.0 * r1 * cos(2.0 * PI * f1Hz / sampleRate)
        val a1_2 = -r1 * r1
        val g1 = 1.0 - a1_1 - a1_2

        val r2 = exp(-PI * 105.0 / sampleRate)
        val a2_1 = 2.0 * r2 * cos(2.0 * PI * f2Hz / sampleRate)
        val a2_2 = -r2 * r2
        val g2 = 1.0 - a2_1 - a2_2

        val r3 = exp(-PI * 145.0 / sampleRate)
        val a3_1 = 2.0 * r3 * cos(2.0 * PI * f3Hz / sampleRate)
        val a3_2 = -r3 * r3
        val g3 = 1.0 - a3_1 - a3_2

        for (i in 0 until n) {
            val frac = i.toDouble() / (n - 1).coerceAtLeast(1)
            phase += f0At(frac) / sampleRate
            if (phase >= 1.0) phase -= 1.0
            val glot = if (phase < 0.40) {
                0.5 * (1.0 - cos(PI * phase / 0.40))
            } else if (phase < 0.56) {
                cos(0.5 * PI * (phase - 0.40) / 0.16)
            } else {
                0.0
            }
            val src = glot - prevSrc
            prevSrc = glot

            val s1 = g1 * src + a1_1 * y1_1 + a1_2 * y1_2
            y1_2 = y1_1; y1_1 = s1
            val s2 = g2 * s1 + a2_1 * y2_1 + a2_2 * y2_2
            y2_2 = y2_1; y2_1 = s2
            val s3 = g3 * s2 + a3_1 * y3_1 + a3_2 * y3_2
            y3_2 = y3_1; y3_1 = s3

            val env = when {
                i < fade -> i.toDouble() / fade
                i > n - fade -> (n - i).toDouble() / fade
                else -> 1.0
            }
            raw[i] = s3 * env
        }
        val peak = raw.maxOfOrNull { abs(it) }?.coerceAtLeast(1e-6) ?: 1.0
        return FloatArray(n) { i -> (raw[i] / peak * ampScale).toFloat() }
    }

    private fun padWithRoomTone(
        speech: FloatArray,
        sampleRate: Int = 16000,
        leadMs: Int = 140,
        tailMs: Int = 140,
        roomAmp: Float = 0.0006f,
        seed: Int = 101
    ): FloatArray {
        val lead = (sampleRate * leadMs) / 1000
        val tail = (sampleRate * tailMs) / 1000
        val out = FloatArray(lead + speech.size + tail)
        val rng = Random(seed)
        for (i in out.indices) {
            out[i] = ((rng.nextDouble() * 2.0 - 1.0) * roomAmp).toFloat()
        }
        for (i in speech.indices) {
            out[lead + i] = (out[lead + i] + speech[i]).coerceIn(-0.98f, 0.98f)
        }
        return out
    }

    private fun addColoredNoiseAtSnr(
        cleanPadded: FloatArray,
        speechRange: IntRange,
        targetSnrDb: Double,
        pinkMix: Double = 0.5,
        seed: Int = 777
    ): FloatArray {
        var sigSq = 0.0
        for (i in speechRange) {
            val v = cleanPadded[i].toDouble()
            sigSq += v * v
        }
        val sigRms = sqrt(sigSq / speechRange.count().coerceAtLeast(1)).coerceAtLeast(1e-5)
        val targetNoiseRms = sigRms / 10.0.pow(targetSnrDb / 20.0)

        val rng = Random(seed)
        val noise = DoubleArray(cleanPadded.size)
        var b0 = 0.0; var b1 = 0.0; var b2 = 0.0
        var nSq = 0.0
        for (i in noise.indices) {
            val w = rng.nextDouble() * 2.0 - 1.0
            b0 = 0.99765 * b0 + w * 0.0990460
            b1 = 0.96300 * b1 + w * 0.2965164
            b2 = 0.57000 * b2 + w * 1.0526913
            val pink = (b0 + b1 + b2 + w * 0.1848) * 0.22
            val n = (1.0 - pinkMix) * w + pinkMix * pink
            noise[i] = n
            nSq += n * n
        }
        val curNoiseRms = sqrt(nSq / noise.size.coerceAtLeast(1)).coerceAtLeast(1e-6)
        val gain = targetNoiseRms / curNoiseRms

        return FloatArray(cleanPadded.size) { i ->
            (cleanPadded[i] + (noise[i] * gain).toFloat()).coerceIn(-0.98f, 0.98f)
        }
    }

    private fun synthesizeCreakyDiplophonicVowel(
        durMs: Int = 420,
        sampleRate: Int = 16000
    ): FloatArray {
        val n = (sampleRate * durMs) / 1000
        val raw = DoubleArray(n)
        val rng = Random(2026)

        // Generate irregular diplophonic glottal pulse train at 48..66 Hz (alternating T0 / 1.35*T0 with shimmer)
        var cursor = 0.0
        var pulseIdx = 0
        while (cursor < n) {
            val frac = cursor / n
            val baseF0 = when {
                frac < 0.20 -> 112.0 - 160.0 * frac // Drop from modal ~112 Hz into fry
                frac < 0.80 -> if (pulseIdx % 2 == 0) 52.0 else 63.0 // 48..68 Hz diplophonic creak
                else -> 58.0 + 180.0 * (frac - 0.80)
            }
            val jitterFactor = if (frac in 0.18..0.82) {
                1.0 + (if (pulseIdx % 2 == 0) 0.14 else -0.12) + (rng.nextDouble() - 0.5) * 0.08
            } else {
                1.0
            }
            val periodSamples = (sampleRate / baseF0) * jitterFactor
            val shimmerGain = if (frac in 0.18..0.82) {
                if (pulseIdx % 2 == 0) 1.0 else 0.52
            } else {
                0.92
            }

            // Sharp glottal excitation pulse
            val pIdx = cursor.roundToInt()
            if (pIdx in 1 until n - 1) {
                raw[pIdx] += shimmerGain
                raw[pIdx + 1] -= 0.55 * shimmerGain
            }
            cursor += periodSamples.coerceAtLeast(80.0)
            pulseIdx++
        }

        // Resonator filter for low-mid vowel [a/ɔ] so low-band energy dominates (>= 0.58)
        val r1 = exp(-PI * 80.0 / sampleRate)
        val a1_1 = 2.0 * r1 * cos(2.0 * PI * 540.0 / sampleRate)
        val a1_2 = -r1 * r1
        val g1 = 1.0 - a1_1 - a1_2

        val r2 = exp(-PI * 110.0 / sampleRate)
        val a2_1 = 2.0 * r2 * cos(2.0 * PI * 1050.0 / sampleRate)
        val a2_2 = -r2 * r2
        val g2 = 1.0 - a2_1 - a2_2

        var y1_1 = 0.0; var y1_2 = 0.0
        var y2_1 = 0.0; var y2_2 = 0.0
        val out = DoubleArray(n)
        for (i in 0 until n) {
            val s1 = g1 * raw[i] + a1_1 * y1_1 + a1_2 * y1_2
            y1_2 = y1_1; y1_1 = s1
            val s2 = g2 * s1 + a2_1 * y2_1 + a2_2 * y2_2
            y2_2 = y2_1; y2_1 = s2
            out[i] = s2
        }
        val peak = out.maxOfOrNull { abs(it) }?.coerceAtLeast(1e-6) ?: 1.0
        return FloatArray(n) { i -> (out[i] / peak * 0.65).toFloat() }
    }

    private fun synthesizeVoicelessFricative(
        durMs: Int = 320,
        sampleRate: Int = 16000,
        seed: Int = 303
    ): FloatArray {
        val n = (sampleRate * durMs) / 1000
        val rng = Random(seed)
        val out = FloatArray(n)
        // Strong 2nd-order high-pass differentiator -> ZCR > 5600 Hz (/s, ʂ/ spectral energy)
        var xPrev1 = 0.0
        var xPrev2 = 0.0
        for (i in 0 until n) {
            val x = rng.nextDouble() * 2.0 - 1.0
            val hp = x - 1.85 * xPrev1 + 0.88 * xPrev2
            xPrev2 = xPrev1
            xPrev1 = x
            out[i] = (hp * 0.14).toFloat().coerceIn(-0.95f, 0.95f)
        }
        return out
    }

    private fun writeWav16(file: File, pcm: FloatArray, sampleRate: Int = 16000) {
        val dataBytes = pcm.size * 2
        val bb = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + dataBytes)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(1)
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataBytes)
        for (v in pcm) {
            bb.putShort((v * 32767f).roundToInt().coerceIn(-32767, 32767).toShort())
        }
        file.writeBytes(bb.array())
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun buildSyntheticNeuralTrack(
        startOffsetSec: Double,
        durationSec: Double,
        hopSec: Double = 0.016,
        f0Fn: (tSec: Double) -> Float,
        confFn: (tSec: Double) -> Float
    ): NeuralPitchTrack {
        val count = ((durationSec / hopSec).toInt() + 1).coerceAtLeast(1)
        val f0 = FloatArray(count)
        val conf = FloatArray(count)
        for (k in 0 until count) {
            val t = startOffsetSec + k * hopSec
            f0[k] = f0Fn(t)
            conf[k] = confFn(t)
        }
        return NeuralPitchTrack(
            hopSec = hopSec,
            startOffsetSec = startOffsetSec,
            f0Hz = f0,
            confidence = conf,
            modelTag = "swift-f0-test"
        )
    }

    @Test
    fun cleanFourTonesNeverTriggerSwiftF0AndMatchClassicBitForBit() {
        val sr = 16000
        val tones = listOf(
            "T1_55" to { _: Double -> 255.0 },
            "T2_35" to { u: Double -> 180.0 + 95.0 * u },
            "T3_214" to { u: Double ->
                if (u < 0.55) 185.0 - 52.0 * (u / 0.55)
                else 133.0 + 82.0 * ((u - 0.55) / 0.45)
            },
            "T4_51" to { u: Double -> 275.0 - 130.0 * u }
        )

        var swiftInvocations = 0
        var denoiseInvocations = 0
        AcousticAnalyzer.testSwiftF0Provider = { samples, rate, startOffsetSec ->
            swiftInvocations++
            buildSyntheticNeuralTrack(startOffsetSec, samples.size.toDouble() / rate, f0Fn = { 200f }, confFn = { 0.95f })
        }
        AuxiliaryDenoiser.testBackendOverride = { samples, _ ->
            denoiseInvocations++
            samples.copyOf()
        }

        for ((name, f0Fn) in tones) {
            val vowel = synthesizeVowel(durMs = 340, sampleRate = sr, f0At = f0Fn)
            val padded = padWithRoomTone(vowel, sampleRate = sr, leadMs = 140, tailMs = 140, roomAmp = 0.0005f)
            val wav = File(tempDir, "clean_$name.wav")
            writeWav16(wav, padded, sr)

            val rawTrack = AcousticAnalyzer.extractBoersmaViterbiPitchTrack(padded, sr, "女", null)
            val lead = (sr * 0.140).roundToInt()
            val decision = AcousticAnalyzer.evaluateSwiftF0Triggers(
                pcm = padded,
                sampleRate = sr,
                rawTrack = rawTrack,
                snrDb = 38f,
                speechStartSample = lead,
                speechEndSample = lead + vowel.size
            )
            assertFalse("Clean $name must NOT trigger SwiftF0 ($decision)", decision.triggered)

            val autoRes = AcousticAnalyzer.analyzeByGender(
                file = wav,
                speakerGender = "女",
                segmentCount = 1,
                segmentLabels = listOf(name),
                engineMode = AcousticEngineMode.AUTO
            )
            val classicRes = AcousticAnalyzer.analyzeByGender(
                file = wav,
                speakerGender = "女",
                segmentCount = 1,
                segmentLabels = listOf(name),
                engineMode = AcousticEngineMode.CLASSIC
            )
            assertNotNull(autoRes)
            assertNotNull(classicRes)
            assertEquals("Clean $name must match CLASSIC rawVoicedPitches bit-for-bit", classicRes!!.rawVoicedPitches, autoRes!!.rawVoicedPitches)
            assertEquals("Clean $name must match CLASSIC contourPoints bit-for-bit", classicRes.contourPoints, autoRes.contourPoints)
            assertEquals("Clean $name must match CLASSIC chaoToneNumbers", classicRes.chaoToneNumbers, autoRes.chaoToneNumbers)
            assertEquals(classicRes.pitchMean, autoRes.pitchMean, 0f)
            assertEquals(classicRes.speakerF1, autoRes.speakerF1)
            assertEquals(classicRes.speakerF2, autoRes.speakerF2)
            assertEquals(classicRes.jitterPercent, autoRes.jitterPercent, 0f)
            assertEquals(classicRes.shimmerPercent, autoRes.shimmerPercent, 0f)
            assertFalse(autoRes.usedAuxDenoiseForF0)
        }

        assertEquals("SwiftF0 must never be called on clean 4-tone recordings", 0, swiftInvocations)
        assertEquals("AuxiliaryDenoiser must never be called on clean 4-tone recordings", 0, denoiseInvocations)
    }

    @Test
    fun noisyZeroToTenDbSpeechRecoversPitchAndToneViaSwiftF0AndAuxDenoise() {
        val sr = 16000
        val leadMs = 150
        val durMs = 360
        val leadSamples = (sr * leadMs) / 1000
        val speechSamples = (sr * durMs) / 1000
        val speechStartSec = leadMs / 1000.0
        val speechEndSec = (leadMs + durMs) / 1000.0

        // Falling tone 51: 265 Hz -> 140 Hz
        val f0Truth: (Double) -> Double = { u -> 265.0 - 125.0 * u.coerceIn(0.0, 1.0) }
        val cleanSpeech = synthesizeVowel(durMs = durMs, sampleRate = sr, f0At = f0Truth)
        val cleanPadded = padWithRoomTone(cleanSpeech, sampleRate = sr, leadMs = leadMs, tailMs = 150, roomAmp = 0.0005f)
        val speechRange = leadSamples until (leadSamples + speechSamples)

        for (targetSnr in listOf(0.0, 5.0, 10.0)) {
            val noisy = addColoredNoiseAtSnr(cleanPadded, speechRange, targetSnrDb = targetSnr, pinkMix = 0.55, seed = 900 + targetSnr.toInt())
            val wav = File(tempDir, "noisy_${targetSnr.toInt()}db.wav")
            writeWav16(wav, noisy, sr)

            // Provide realistic SwiftF0 oracle on the speech span + clean aux denoiser for severe noise
            AcousticAnalyzer.testSwiftF0Provider = { samples, rate, startOffsetSec ->
                buildSyntheticNeuralTrack(
                    startOffsetSec = startOffsetSec,
                    durationSec = samples.size.toDouble() / rate,
                    hopSec = 0.016,
                    f0Fn = { t ->
                        if (t in speechStartSec..speechEndSec) {
                            val u = (t - speechStartSec) / (speechEndSec - speechStartSec)
                            f0Truth(u).toFloat()
                        } else {
                            0f
                        }
                    },
                    confFn = { t -> if (t in speechStartSec..speechEndSec) 0.92f else 0.12f }
                )
            }
            AuxiliaryDenoiser.testBackendOverride = { _, _ -> cleanPadded.copyOf() }

            val res = AcousticAnalyzer.analyzeByGender(
                file = wav,
                speakerGender = "女",
                segmentCount = 1,
                pitchRange = 130f to 285f,
                segmentLabels = listOf("大"),
                engineMode = AcousticEngineMode.AUTO
            )
            assertNotNull("Noisy ${targetSnr}dB result should not be null", res)
            assertTrue("Noisy ${targetSnr}dB should recover valid voiced F0", res!!.isValidVoiced)
            assertTrue("Noisy ${targetSnr}dB should have >= 20 voiced frames, got ${res.rawVoicedPitches.size}", res.rawVoicedPitches.size >= 20)
            assertTrue("Noisy ${targetSnr}dB pitchMean should stay near truth (~195 Hz), got ${res.pitchMean}", res.pitchMean in 165f..230f)
            // Contour should show clear falling movement (start significantly higher than end)
            assertTrue(
                "Noisy ${targetSnr}dB falling contour expected p0 > p4 + 0.15, got ${res.contourPoints}",
                res.contourPoints.size >= 5 && res.contourPoints.first() > res.contourPoints.last() + 0.15f
            )
        }
    }

    @Test
    fun creakyVoice48To68HzRecoversContinuousLowF0AndPreservesCreakyAlert() {
        val sr = 16000
        val leadMs = 140
        val durMs = 420
        val creakySpeech = synthesizeCreakyDiplophonicVowel(durMs = durMs, sampleRate = sr)
        val padded = padWithRoomTone(creakySpeech, sampleRate = sr, leadMs = leadMs, tailMs = 140, roomAmp = 0.0004f)
        val wav = File(tempDir, "creaky_48_68hz.wav")
        writeWav16(wav, padded, sr)

        val speechStartSec = leadMs / 1000.0
        val speechEndSec = (leadMs + durMs) / 1000.0
        val speechStartSample = (sr * leadMs) / 1000
        val speechEndSample = speechStartSample + creakySpeech.size

        // 1. Raw Boersma (min 65 Hz) drops out on the 48..63 Hz creaky core
        val rawTrack = AcousticAnalyzer.extractBoersmaViterbiPitchTrack(padded, sr, "男", null)
        val decision = AcousticAnalyzer.evaluateSwiftF0Triggers(
            pcm = padded,
            sampleRate = sr,
            rawTrack = rawTrack,
            snrDb = 30f,
            speechStartSample = speechStartSample,
            speechEndSample = speechEndSample
        )
        assertTrue(
            "Creaky 48..68 Hz voice must trigger Trigger B or C ($decision)",
            decision.triggerBCreakOrWeakAcf || decision.triggerCOctaveJumpOrMiss
        )

        // 2. SwiftF0 supplies 50..64 Hz creaky valley down below 65 Hz
        val swiftCreakTrack = buildSyntheticNeuralTrack(
            startOffsetSec = 0.0,
            durationSec = padded.size.toDouble() / sr,
            hopSec = 0.016,
            f0Fn = { t ->
                if (t in speechStartSec..speechEndSec) {
                    val u = ((t - speechStartSec) / (speechEndSec - speechStartSec)).coerceIn(0.0, 1.0)
                    when {
                        u < 0.20 -> (108.0 - 240.0 * u).toFloat()
                        u < 0.80 -> (56.0 + 6.0 * sin(u * 12.0)).toFloat() // 50..62 Hz creaky fry (strictly inside 48..68 Hz)
                        else -> (60.0 + 180.0 * (u - 0.80)).toFloat()
                    }
                } else {
                    0f
                }
            },
            confFn = { t -> if (t in speechStartSec..speechEndSec) 0.86f else 0.10f }
        )

        val fusedTrack = AcousticAnalyzer.fusePitchTracksWithJointViterbi(
            rawPcm = padded,
            sampleRate = sr,
            rawTrack = rawTrack,
            snrDb = 30f,
            neuralTrack = swiftCreakTrack
        )

        // Verify continuous F0 below 65 Hz recovered
        val lowCreakFrames = (0 until fusedTrack.totalFrames).count { f ->
            fusedTrack.frameIsVoicedSeq[f] && fusedTrack.framePitchHz[f] in 46.875f..64.9f
        }
        assertTrue(
            "Expected >= 12 continuous creaky frames in 47..65 Hz after SwiftF0 fusion, got $lowCreakFrames",
            lowCreakFrames >= 12
        )

        // Verify decoupling invariant: NN-rescued frames have frameConfidence >= 0.42f while
        // physical frameMaxAcf is strictly preserved untouched from rawTrack!
        var nnCount = 0
        for (f in 0 until fusedTrack.totalFrames) {
            if (fusedTrack.framePitchSource[f] == AcousticAnalyzer.PITCH_SRC_NN) {
                nnCount++
                assertTrue(
                    "NN fallback frame $f must have frameConfidence >= 0.42f, got ${fusedTrack.frameConfidence[f]}",
                    fusedTrack.frameConfidence[f] >= 0.42f
                )
                assertEquals(
                    "NN fallback frame $f must NEVER overwrite physical raw frameMaxAcf",
                    rawTrack.frameMaxAcf[f],
                    fusedTrack.frameMaxAcf[f],
                    1e-6f
                )
            }
        }
        assertTrue("Expected NN fallback frames on creaky valley", nnCount >= 10)

        // End-to-end analyzeByGender: recovers continuous <65 Hz F0 AND retains creakyBreaks > 0 alert!
        AcousticAnalyzer.testSwiftF0Provider = { _, _, _ -> swiftCreakTrack }
        val res = AcousticAnalyzer.analyzeByGender(
            file = wav,
            speakerGender = "男",
            segmentCount = 1,
            segmentLabels = listOf("马"),
            engineMode = AcousticEngineMode.AUTO
        )
        assertNotNull(res)
        assertTrue("Creaky voice must be valid voiced after SwiftF0 fusion", res!!.isValidVoiced)
        assertTrue(
            "Single-word trajectory must pass through < 60 Hz creaky pitches (min=${res.rawVoicedPitches.minOrNull()})",
            (res.rawVoicedPitches.minOrNull() ?: 999f) < 60f
        )
        assertTrue(
            "Creaky-voice quality alert MUST be preserved (creakyBreaks=${res.creakyBreaks}, jitter=${res.jitterPercent}, shimmer=${res.shimmerPercent})",
            res.creakyBreaks > 0
        )

        // Speaker corpus calibration isolation: bulk calibration keeps classic 60..500 Hz modal floor
        val projDir = File(tempDir, "calib_proj").apply { mkdirs() }
        for (idx in 1..4) {
            val modalWav = File(projDir, "word_${idx}_speaker_1_${1000L + idx}.wav")
            val modal = padWithRoomTone(
                synthesizeVowel(durMs = 300, sampleRate = sr, f0At = { 125.0 + idx * 8.0 }),
                sampleRate = sr
            )
            writeWav16(modalWav, modal, sr)
        }
        val creakCorpusWav = File(projDir, "word_5_speaker_1_1005.wav")
        writeWav16(creakCorpusWav, padded, sr)

        val stats = AcousticAnalyzer.resolveSpeakerCorpusStats(projDir, 1L, "男", null)
        assertNotNull(stats)
        assertTrue(
            "Speaker corpus pitchRange floor must stay >= 60 Hz despite creaky token, got ${stats!!.pitchRange}",
            stats.pitchRange.first >= 60f
        )
    }

    @Test
    fun voicelessFricativesAndPureNoiseEnforceStrictZeroHallucination() {
        val sr = 16000
        val fric = synthesizeVoicelessFricative(durMs = 320, sampleRate = sr)
        val fricPadded = padWithRoomTone(fric, sampleRate = sr, leadMs = 120, tailMs = 120, roomAmp = 0.0005f)
        val fricWav = File(tempDir, "voiceless_s.wav")
        writeWav16(fricWav, fricPadded, sr)

        // Even if a noisy neural model hallucinates c_nn = 0.85 (< 0.90) on zcrHz > 5400 fricative,
        // Rule 3 must strictly forbid injection -> zero voiced frames!
        AcousticAnalyzer.testSwiftF0Provider = { samples, rate, startOffsetSec ->
            buildSyntheticNeuralTrack(
                startOffsetSec = startOffsetSec,
                durationSec = samples.size.toDouble() / rate,
                f0Fn = { 210f },
                confFn = { 0.85f }
            )
        }

        val fricRes = AcousticAnalyzer.analyzeByGender(
            file = fricWav,
            speakerGender = "女",
            segmentCount = 1,
            segmentLabels = listOf("丝"),
            engineMode = AcousticEngineMode.AUTO
        )
        assertNotNull(fricRes)
        assertFalse("Voiceless fricative /s/ must remain unvoiced (zero hallucination)", fricRes!!.isValidVoiced)
        assertTrue("Voiceless fricative /s/ must emit 0 voiced pitches, got ${fricRes.rawVoicedPitches.size}", fricRes.rawVoicedPitches.isEmpty())

        // Also verify dual-low silence on pure background noise (c_nn = 0.62 < 0.68)
        val rng = Random(505)
        val pureNoise = FloatArray(sr / 2) { ((rng.nextDouble() * 2.0 - 1.0) * 0.008).toFloat() }
        val noiseWav = File(tempDir, "pure_noise.wav")
        writeWav16(noiseWav, pureNoise, sr)

        AcousticAnalyzer.testSwiftF0Provider = { samples, rate, startOffsetSec ->
            buildSyntheticNeuralTrack(
                startOffsetSec = startOffsetSec,
                durationSec = samples.size.toDouble() / rate,
                f0Fn = { 160f },
                confFn = { 0.62f }
            )
        }
        val noiseRes = AcousticAnalyzer.analyzeByGender(
            file = noiseWav,
            speakerGender = "男",
            segmentCount = 1,
            segmentLabels = listOf("noise"),
            engineMode = AcousticEngineMode.AUTO
        )
        assertNotNull(noiseRes)
        assertFalse("Pure low-confidence noise must stay unvoiced", noiseRes!!.isValidVoiced)
    }

    @Test
    fun crossFrameRateAlignment16msTo10msUsesSafeLogInterpolationWithoutEdgeArtifacts() {
        val track = NeuralPitchTrack(
            hopSec = 0.016,
            startOffsetSec = 0.020,
            f0Hz = floatArrayOf(100f, 120f, 240f, 240f),
            confidence = floatArrayOf(0.90f, 0.90f, 0.90f, 0.20f),
            modelTag = "swift-f0-test"
        )
        // Boersma frameSize = 640 (40ms @ 16k), hopSize = 160 (10ms) -> frame f center = 0.020 + f * 0.010
        // f=0 -> t=0.020 (k=0 exact: 100 Hz)
        // f=1 -> t=0.030 (between k=0 @ 0.020 [100 Hz, c=0.9] and k=1 @ 0.036 [120 Hz, c=0.9], alpha=10/16=0.625)
        // f=2 -> t=0.040 (between k=1 @ 0.036 [120 Hz] and k=2 @ 0.052 [240 Hz]: 1.0 oct >= 0.35 oct -> NO log interp!)
        // f=4 -> t=0.060 (between k=2 @ 0.052 [240 Hz, c=0.9] and k=3 @ 0.068 [240 Hz, c=0.2]: c1 < 0.65 -> pick higher conf k=2)
        val aligned = AcousticAnalyzer.alignNeuralPitchTrackToBoersmaGrid(
            neuralTrack = track,
            totalFrames = 6,
            hopSize = 160,
            frameSize = 640,
            sampleRate = 16000
        )

        assertEquals(100f, aligned.f0Hz[0], 0.01f)
        val expectedGeom = exp((1.0 - 0.625) * ln(100.0) + 0.625 * ln(120.0)).toFloat()
        assertEquals("Expected geometric log2 interpolation between high-conf smooth frames", expectedGeom, aligned.f0Hz[1], 0.2f)
        assertTrue(
            "Octave-jump pair (120 vs 240 Hz) must NOT interpolate an artificial midpoint (~165 Hz), got ${aligned.f0Hz[2]}",
            abs(aligned.f0Hz[2] - 120f) < 1f || abs(aligned.f0Hz[2] - 240f) < 1f
        )
        assertEquals(240f, aligned.f0Hz[4], 0.01f)
    }

    @Test
    fun auxDenoiserPreservesWavSha256AndNeverContaminatesFormantsOrJitterShimmer() {
        val sr = 44100 // Canonical PhonAcq recording sample rate
        val leadMs = 150
        val durMs = 360
        val leadSamples = (sr * leadMs) / 1000
        val speechSamples = (sr * durMs) / 1000
        val cleanSpeech = synthesizeVowel(
            durMs = durMs,
            sampleRate = sr,
            f0At = { u -> 215.0 - 10.0 * u },
            f1Hz = 740.0,
            f2Hz = 1280.0,
            f3Hz = 2780.0
        )
        val cleanPadded = padWithRoomTone(cleanSpeech, sampleRate = sr, leadMs = leadMs, tailMs = 150, roomAmp = 0.0005f)
        val speechRange = leadSamples until (leadSamples + speechSamples)
        // ~9 dB noisy audio: snrDb < 14 dB so AuxiliaryDenoiser triggers, while raw Boersma still gets voiced frames
        val noisyPcm = addColoredNoiseAtSnr(cleanPadded, speechRange, targetSnrDb = 9.0, pinkMix = 0.4, seed = 404)

        val wav = File(tempDir, "noisy_archive_guard.wav")
        writeWav16(wav, noisyPcm, sr)
        val shaBefore = sha256Hex(wav)

        // Deliberately return a spectrally-distorted vowel [i] (F1=300, F2=2350) with the SAME F0 from the mock denoiser
        // to prove that F1/F2/F3 and Jitter/Shimmer NEVER touch AuxDenoisedPcm!
        val distortedDenoised = padWithRoomTone(
            synthesizeVowel(
                durMs = durMs,
                sampleRate = sr,
                f0At = { u -> 215.0 - 10.0 * u },
                f1Hz = 300.0,
                f2Hz = 2350.0,
                f3Hz = 3100.0
            ),
            sampleRate = sr,
            leadMs = leadMs,
            tailMs = 150,
            roomAmp = 0.0002f
        )

        // Check in-memory immutability of RawFieldPcm input array
        val rawBeforeCopy = noisyPcm.copyOf()
        AuxiliaryDenoiser.testBackendOverride = { _, _ -> distortedDenoised.copyOf() }
        val auxObj = AuxiliaryDenoiser.createInMemoryOrNull(RawFieldPcm(noisyPcm), sr, snrDb = 9.0f)
        assertNotNull(auxObj)
        assertTrue("RawFieldPcm array must never be mutated in place", rawBeforeCopy.contentEquals(noisyPcm))

        // Run 1: AuxiliaryDenoiser ON (returns spectrally distorted [i]-like denoised PCM)
        AcousticAnalyzer.clearCache()
        val withAux = AcousticAnalyzer.analyzeByGender(
            file = wav,
            speakerGender = "女",
            segmentCount = 1,
            segmentLabels = listOf("阿"),
            engineMode = AcousticEngineMode.AUTO
        )

        // Run 2: AuxiliaryDenoiser OFF (null backend)
        AuxiliaryDenoiser.testBackendOverride = null
        AcousticAnalyzer.clearCache()
        val withoutAux = AcousticAnalyzer.analyzeByGender(
            file = wav,
            speakerGender = "女",
            segmentCount = 1,
            segmentLabels = listOf("阿"),
            engineMode = AcousticEngineMode.AUTO
        )

        val shaAfter = sha256Hex(wav)
        assertEquals("Original lossless WAV SHA-256 MUST remain 100% immutable", shaBefore, shaAfter)

        assertNotNull(withAux)
        assertNotNull(withoutAux)
        assertTrue("Expected snrDb < 14 dB so AuxDenoiser triggers, got ${withAux!!.snrDb}", withAux.snrDb < 14.0f)
        assertFalse("AuxDenoiser OFF must report usedAuxDenoiseForF0 == false", withoutAux!!.usedAuxDenoiseForF0)

        // Strict bit-for-bit isolation of physical red-line metrics (F1, F2, F3, Jitter, Shimmer)
        assertEquals("F1 MUST be bit-for-bit identical with AuxDenoiser ON vs OFF", withoutAux.speakerF1, withAux.speakerF1)
        assertEquals("F2 MUST be bit-for-bit identical with AuxDenoiser ON vs OFF", withoutAux.speakerF2, withAux.speakerF2)
        assertEquals("F3 MUST be bit-for-bit identical with AuxDenoiser ON vs OFF", withoutAux.speakerF3, withAux.speakerF3)
        assertEquals("Jitter MUST be bit-for-bit identical with AuxDenoiser ON vs OFF", withoutAux.jitterPercent, withAux.jitterPercent, 0f)
        assertEquals("Shimmer MUST be bit-for-bit identical with AuxDenoiser ON vs OFF", withoutAux.shimmerPercent, withAux.shimmerPercent, 0f)

        // Verify RawFieldPcm overload of extractWidebandSpectrogram works cleanly
        val spec = FormantTrajectoryAndSpectrogramExtractor.extractWidebandSpectrogram(
            pcm = RawFieldPcm(noisyPcm),
            sampleRate = sr,
            speakerGender = "女"
        )
        assertNotNull(spec)
        assertTrue(spec!!.normalizedDbGrid.isNotEmpty())
    }

    @Test
    fun classicModeAndUnavailableNativeGracefullyDegradeAndDiskCacheV5RoundTrips() {
        val sr = 16000
        val clean = synthesizeVowel(durMs = 300, sampleRate = sr, f0At = { 185.0 })
        val padded = padWithRoomTone(clean, sampleRate = sr, leadMs = 120, tailMs = 120)
        val noisy = addColoredNoiseAtSnr(padded, (sr * 120 / 1000) until (sr * 420 / 1000), targetSnrDb = 6.0, seed = 88)
        val wav = File(tempDir, "classic_fallback.wav")
        writeWav16(wav, noisy, sr)

        var swiftCalls = 0
        var denoiseCalls = 0
        AcousticAnalyzer.testSwiftF0Provider = { _, _, _ ->
            swiftCalls++
            throw RuntimeException("simulated native failure")
        }
        AuxiliaryDenoiser.testBackendOverride = { _, _ ->
            denoiseCalls++
            throw RuntimeException("simulated denoiser failure")
        }

        // CLASSIC mode must completely bypass both SwiftF0 and AuxiliaryDenoiser
        val classicRes = AcousticAnalyzer.analyzeByGender(
            file = wav,
            speakerGender = "女",
            segmentCount = 1,
            segmentLabels = listOf("测"),
            engineMode = AcousticEngineMode.CLASSIC
        )
        assertNotNull(classicRes)
        assertEquals(0, swiftCalls)
        assertEquals(0, denoiseCalls)
        assertFalse(classicRes!!.usedAuxDenoiseForF0)

        // AUTO mode with failing native providers must gracefully degrade without throwing
        AcousticAnalyzer.clearCache()
        val degradedRes = AcousticAnalyzer.analyzeByGender(
            file = wav,
            speakerGender = "女",
            segmentCount = 1,
            segmentLabels = listOf("测"),
            engineMode = AcousticEngineMode.AUTO
        )
        assertNotNull(degradedRes)
        assertFalse(degradedRes!!.usedAuxDenoiseForF0)
        assertEquals(classicRes.pitchMean, degradedRes.pitchMean, 1e-4f)

        // Disk cache schema v5 round-trip for usedAuxDenoiseForF0
        val cacheProj = File(tempDir, "cache_v5_proj").apply { mkdirs() }
        val dummyWav = File(cacheProj, "word_1_speaker_1_12345.wav")
        writeWav16(dummyWav, padded, sr)
        val sampleWithFlag = classicRes.copy(usedAuxDenoiseForF0 = true)
        val diskKey = AcousticFeatureDiskCache.buildAnalysisKey(dummyWav, "女", 1, -1, -1, -1, "eng=smart|测")
        AcousticFeatureDiskCache.putAnalysis(dummyWav, diskKey, sampleWithFlag, deferFlush = false)
        AcousticFeatureDiskCache.flushProject(cacheProj)
        AcousticFeatureDiskCache.clearMemoryIndex()

        val reloaded = AcousticFeatureDiskCache.getAnalysis(dummyWav, diskKey)
        assertNotNull("Disk cache v5 entry should reload after flush", reloaded)
        assertTrue("usedAuxDenoiseForF0=true must survive disk cache v5 round-trip", reloaded!!.usedAuxDenoiseForF0)
    }

    @Test
    fun deferredSubharmonicRatioMatchesEagerReferenceForClassicViterbiAndJointFusion() {
        val sr = 16000
        val speech = synthesizeCreakyDiplophonicVowel(durMs = 420, sampleRate = sr)
        val padded = padWithRoomTone(speech, sampleRate = sr, leadMs = 120, tailMs = 120, roomAmp = 0.0004f)

        val rawTrack = AcousticAnalyzer.extractBoersmaViterbiPitchTrack(padded, sr, "男", null)
        assertTrue("Expected voiced frames in creaky vowel", rawTrack.voicedPitchList.isNotEmpty())

        var multiCandVoicedFrames = 0
        var uncomputedNonWinningCands = 0
        for (f in 0 until rawTrack.totalFrames) {
            val base = f * rawTrack.candStride
            val cnt = rawTrack.candCnt[f]
            if (rawTrack.frameIsVoicedSeq[f]) {
                var computedSlot = -1
                var computedCount = 0
                for (k in 1 until cnt) {
                    if (rawTrack.candSubharm[base + k] >= 0.0) {
                        computedSlot = k
                        computedCount++
                    } else {
                        uncomputedNonWinningCands++
                    }
                }
                assertEquals(
                    "Exactly one winning candidate per voiced frame should compute subharmonic ratio",
                    1,
                    computedCount
                )
                if (cnt > 2) multiCandVoicedFrames++
                val expected = AcousticAnalyzer.computeWideWindowSubharmonicRatio(
                    pcm = padded,
                    frameCenter = f * rawTrack.hopSize + rawTrack.frameSize / 2,
                    lag = rawTrack.candLag[base + computedSlot],
                    sampleRate = sr
                ).toFloat()
                assertEquals(
                    "Deferred frameSubharmonicRatio[$f] must match direct calculation bit-for-bit",
                    expected,
                    rawTrack.frameSubharmonicRatio[f],
                    0f
                )
            } else {
                assertEquals("Unvoiced frame $f must have 0f subharmonic ratio", 0f, rawTrack.frameSubharmonicRatio[f], 0f)
                for (k in 0 until cnt) {
                    assertEquals(
                        "Unvoiced frame $f slot $k must remain at -1.0 sentinel",
                        -1.0,
                        rawTrack.candSubharm[base + k],
                        0.0
                    )
                }
            }
        }
        assertTrue(
            "Expected voiced frames with multiple DSP candidates to exercise deferred skipping",
            multiCandVoicedFrames > 0 && uncomputedNonWinningCands > 0
        )

        // Build an eagerly populated reference BoersmaPitchTrack where every DSP candidate's
        // subharmonic ratio is pre-computed before joint Viterbi fusion.
        val eagerCandSubharm = rawTrack.candSubharm.copyOf()
        for (f in 0 until rawTrack.totalFrames) {
            val base = f * rawTrack.candStride
            val center = f * rawTrack.hopSize + rawTrack.frameSize / 2
            for (k in 1 until rawTrack.candCnt[f]) {
                eagerCandSubharm[base + k] = AcousticAnalyzer.computeWideWindowSubharmonicRatio(
                    pcm = padded,
                    frameCenter = center,
                    lag = rawTrack.candLag[base + k],
                    sampleRate = sr
                )
            }
        }
        val eagerRawTrack = AcousticAnalyzer.BoersmaPitchTrack(
            hopSize = rawTrack.hopSize,
            frameSize = rawTrack.frameSize,
            totalFrames = rawTrack.totalFrames,
            sampleRate = rawTrack.sampleRate,
            searchMinHz = rawTrack.searchMinHz,
            searchMaxHz = rawTrack.searchMaxHz,
            noiseFloor = rawTrack.noiseFloor,
            maxFrameRms = rawTrack.maxFrameRms,
            framePitchHz = rawTrack.framePitchHz.copyOf(),
            frameMaxAcf = rawTrack.frameMaxAcf.copyOf(),
            frameRawBestAcf = rawTrack.frameRawBestAcf.copyOf(),
            frameConfidence = rawTrack.frameConfidence.copyOf(),
            framePitchSource = rawTrack.framePitchSource.copyOf(),
            frameRmsArr = rawTrack.frameRmsArr.copyOf(),
            frameSubharmonicRatio = rawTrack.frameSubharmonicRatio.copyOf(),
            frameZcrHz = rawTrack.frameZcrHz.copyOf(),
            frameIsVoicedSeq = rawTrack.frameIsVoicedSeq.copyOf(),
            maxVoicedFrameRms = rawTrack.maxVoicedFrameRms,
            voicedPitchList = rawTrack.voicedPitchList.toList(),
            candStride = rawTrack.candStride,
            candFreq = rawTrack.candFreq.copyOf(),
            candStr = rawTrack.candStr.copyOf(),
            candRawR = rawTrack.candRawR.copyOf(),
            candSubharm = eagerCandSubharm,
            candLag = rawTrack.candLag.copyOf(),
            candCnt = rawTrack.candCnt.copyOf()
        )

        // Target an alternate (uncomputed) raw DSP candidate via SwiftF0 Rule 1 consensus boost
        // so joint Viterbi selects a previously deferred candidate and computes it on demand.
        val altFreqByFrame = FloatArray(rawTrack.totalFrames)
        for (f in 0 until rawTrack.totalFrames) {
            val base = f * rawTrack.candStride
            for (k in 1 until rawTrack.candCnt[f]) {
                if (rawTrack.candSubharm[base + k] < 0.0 && rawTrack.candFreq[base + k] > 0.0) {
                    altFreqByFrame[f] = rawTrack.candFreq[base + k].toFloat()
                    break
                }
            }
        }
        val hopSec = rawTrack.hopSize.toDouble() / sr
        val startOffsetSec = (rawTrack.frameSize * 0.5) / sr
        val neuralTrack = NeuralPitchTrack(
            hopSec = hopSec,
            startOffsetSec = startOffsetSec,
            f0Hz = FloatArray(rawTrack.totalFrames) { f -> altFreqByFrame[f] },
            confidence = FloatArray(rawTrack.totalFrames) { f -> if (altFreqByFrame[f] > 0f) 0.96f else 0.10f },
            modelTag = "swift-f0-alt-cand-test"
        )

        val fusedDeferred = AcousticAnalyzer.fusePitchTracksWithJointViterbi(
            rawPcm = padded,
            sampleRate = sr,
            rawTrack = rawTrack,
            snrDb = 10f,
            neuralTrack = neuralTrack
        )
        val fusedEager = AcousticAnalyzer.fusePitchTracksWithJointViterbi(
            rawPcm = padded,
            sampleRate = sr,
            rawTrack = eagerRawTrack,
            snrDb = 10f,
            neuralTrack = neuralTrack
        )

        var switchedToDeferredRawDsp = 0
        for (f in 0 until rawTrack.totalFrames) {
            val base = f * rawTrack.candStride
            for (k in 1 until rawTrack.candCnt[f]) {
                if (rawTrack.candSubharm[base + k] < 0.0 && fusedDeferred.candSubharm[base + k] >= 0.0) {
                    switchedToDeferredRawDsp++
                }
            }
        }
        assertTrue(
            "Expected joint Viterbi to select and populate at least one previously deferred raw DSP candidate",
            switchedToDeferredRawDsp > 0
        )
        assertTrue(
            "Joint fusion frameSubharmonicRatio must match eager reference bit-for-bit",
            fusedEager.frameSubharmonicRatio.contentEquals(fusedDeferred.frameSubharmonicRatio)
        )
        assertTrue(
            "Joint fusion framePitchHz must match eager reference bit-for-bit",
            fusedEager.framePitchHz.contentEquals(fusedDeferred.framePitchHz)
        )
        assertTrue(
            "Joint fusion frameMaxAcf must match eager reference bit-for-bit",
            fusedEager.frameMaxAcf.contentEquals(fusedDeferred.frameMaxAcf)
        )
    }

    @Test
    fun computeSubharmonicRatioFalseZerosSubharmonicsAndPreservesPitchTrack() {
        val sr = 48000
        val vowel = synthesizeVowel(durMs = 360, sampleRate = sr, f0At = { u -> 210.0 - 45.0 * u })
        val padded = padWithRoomTone(vowel, sampleRate = sr, leadMs = 120, tailMs = 120, roomAmp = 0.0005f)

        val withSub = AcousticAnalyzer.extractBoersmaViterbiPitchTrack(
            pcm = padded,
            sampleRate = sr,
            normGender = "女",
            pitchRange = null,
            computeSubharmonicRatio = true
        )
        val withoutSub = AcousticAnalyzer.extractBoersmaViterbiPitchTrack(
            pcm = padded,
            sampleRate = sr,
            normGender = "女",
            pitchRange = null,
            computeSubharmonicRatio = false
        )

        assertTrue("Expected non-zero subharmonic ratios when enabled", withSub.frameSubharmonicRatio.any { it > 0f })
        assertTrue(
            "frameSubharmonicRatio must be all 0f when computeSubharmonicRatio=false",
            withoutSub.frameSubharmonicRatio.all { it == 0f }
        )
        assertTrue(
            "candSubharm must remain at -1.0 sentinel when computeSubharmonicRatio=false",
            withoutSub.candSubharm.all { it == -1.0 }
        )
        assertTrue(
            "framePitchHz must be bit-for-bit identical regardless of computeSubharmonicRatio",
            withSub.framePitchHz.contentEquals(withoutSub.framePitchHz)
        )
        assertTrue(
            "frameMaxAcf must be bit-for-bit identical regardless of computeSubharmonicRatio",
            withSub.frameMaxAcf.contentEquals(withoutSub.frameMaxAcf)
        )
        assertTrue(
            "frameIsVoicedSeq must be identical regardless of computeSubharmonicRatio",
            withSub.frameIsVoicedSeq.contentEquals(withoutSub.frameIsVoicedSeq)
        )
        assertEquals(withSub.voicedPitchList, withoutSub.voicedPitchList)
    }

    @Test
    fun deferredAndDisabledSubharmonicRatioReduce48kHzLatency() {
        val sr = 48000
        val vowel = synthesizeVowel(durMs = 1220, sampleRate = sr, f0At = { u -> 185.0 + 45.0 * sin(PI * u) })
        val padded = padWithRoomTone(vowel, sampleRate = sr, leadMs = 140, tailMs = 140, roomAmp = 0.0005f)
        val wav = File(tempDir, "bench_48k_1500ms.wav")
        writeWav16(wav, padded, sr)

        // Warm up JIT for both extractBoersmaViterbiPitchTrack and analyzeByGender
        for (i in 0 until 5) {
            AcousticAnalyzer.extractBoersmaViterbiPitchTrack(padded, sr, "女", null, computeSubharmonicRatio = true)
            AcousticAnalyzer.extractBoersmaViterbiPitchTrack(padded, sr, "女", null, computeSubharmonicRatio = false)
            AcousticAnalyzer.clearCache()
            val res = AcousticAnalyzer.analyzeByGender(
                file = wav,
                speakerGender = "女",
                segmentCount = 1,
                segmentLabels = listOf("warmup_$i"),
                engineMode = AcousticEngineMode.CLASSIC
            )
            assertNotNull(res)
        }

        // Measure total vs winning candidates to verify scan reduction
        val sampleTrack = AcousticAnalyzer.extractBoersmaViterbiPitchTrack(padded, sr, "女", null, computeSubharmonicRatio = true)
        var totalDspCands = 0
        var winningDspCands = 0
        for (f in 0 until sampleTrack.totalFrames) {
            totalDspCands += (sampleTrack.candCnt[f] - 1).coerceAtLeast(0)
            if (sampleTrack.frameIsVoicedSeq[f]) winningDspCands++
        }
        assertTrue(
            "Expected multiple DSP candidates per voiced frame (total=$totalDspCands, winning=$winningDspCands)",
            totalDspCands >= winningDspCands * 2
        )

        val iters = 11
        val eagerMs = DoubleArray(iters)
        val deferredMs = DoubleArray(iters)
        val disabledMs = DoubleArray(iters)
        val analyzeMs = DoubleArray(iters)

        for (i in 0 until iters) {
            val tEager0 = System.nanoTime()
            val eagerTrack = AcousticAnalyzer.extractBoersmaViterbiPitchTrack(
                padded, sr, "女", null, computeSubharmonicRatio = true
            )
            // Simulate pre-change eager computation on all non-winning candidates
            for (f in 0 until eagerTrack.totalFrames) {
                val base = f * eagerTrack.candStride
                val center = f * eagerTrack.hopSize + eagerTrack.frameSize / 2
                for (k in 1 until eagerTrack.candCnt[f]) {
                    if (eagerTrack.candSubharm[base + k] < 0.0) {
                        AcousticAnalyzer.computeWideWindowSubharmonicRatio(
                            pcm = padded,
                            frameCenter = center,
                            lag = eagerTrack.candLag[base + k],
                            sampleRate = sr
                        )
                    }
                }
            }
            eagerMs[i] = (System.nanoTime() - tEager0) / 1_000_000.0

            val tDef0 = System.nanoTime()
            AcousticAnalyzer.extractBoersmaViterbiPitchTrack(
                padded, sr, "女", null, computeSubharmonicRatio = true
            )
            deferredMs[i] = (System.nanoTime() - tDef0) / 1_000_000.0

            val tDis0 = System.nanoTime()
            AcousticAnalyzer.extractBoersmaViterbiPitchTrack(
                padded, sr, "女", null, computeSubharmonicRatio = false
            )
            disabledMs[i] = (System.nanoTime() - tDis0) / 1_000_000.0

            AcousticAnalyzer.clearCache()
            val tAna0 = System.nanoTime()
            val res = AcousticAnalyzer.analyzeByGender(
                file = wav,
                speakerGender = "女",
                segmentCount = 1,
                segmentLabels = listOf("bench_$i"),
                engineMode = AcousticEngineMode.CLASSIC
            )
            analyzeMs[i] = (System.nanoTime() - tAna0) / 1_000_000.0
            assertNotNull(res)
            assertTrue("Expected valid voiced result", res!!.isValidVoiced)
        }

        eagerMs.sort()
        deferredMs.sort()
        disabledMs.sort()
        analyzeMs.sort()
        val eagerMed = eagerMs[iters / 2]
        val deferredMed = deferredMs[iters / 2]
        val disabledMed = disabledMs[iters / 2]
        val analyzeMed = analyzeMs[iters / 2]
        println(
            "BENCHMARK 1.5s 48kHz: eager=${"%.2f".format(eagerMed)}ms, " +
                "deferred=${"%.2f".format(deferredMed)}ms, " +
                "disabled=${"%.2f".format(disabledMed)}ms, " +
                "analyzeByGender(CLASSIC)=${"%.2f".format(analyzeMed)}ms " +
                "(cands=$totalDspCands, winning=$winningDspCands)"
        )
        assertTrue(
            "Expected deferred (${"%.2f".format(deferredMed)} ms) to be faster than eager (${"%.2f".format(eagerMed)} ms)",
            deferredMed < eagerMed
        )
        assertTrue(
            "Expected disabled (${"%.2f".format(disabledMed)} ms) to be faster than eager (${"%.2f".format(eagerMed)} ms)",
            disabledMed < eagerMed
        )
    }
}
