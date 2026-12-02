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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Unit tests for Phase 1 Direction 1:
 * SegNetV2 8-channel manner/articulatory fusion for vowel formant de-nasalization,
 * TBU pitch purification (strictly preserving voiced nasal codas), checked-tone stop closure,
 * creaky-voice vowel-core gating, and graceful degradation.
 */
class SegMannerFusionUnitTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("phonacq_seg_manner_fusion_test").toFile()
        AcousticAnalyzer.defaultEngineMode = AcousticEngineMode.AUTO
        AcousticAnalyzer.clearCache()
    }

    @After
    fun tearDown() {
        AcousticAnalyzer.defaultEngineMode = AcousticEngineMode.AUTO
        AcousticAnalyzer.clearCache()
        tempDir.deleteRecursively()
    }

    private fun qByte(p: Float): Byte = (p.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255).toByte()

    private fun buildProfile(
        numFrames: Int,
        originSec: Double = 0.005,
        hopMs: Int = 10,
        frameFn: (tSec: Double) -> FloatArray
    ): SegAcousticProfile {
        val data = ByteArray(numFrames * 8)
        val hopSec = hopMs / 1000.0
        for (f in 0 until numFrames) {
            val tSec = originSec + f * hopSec
            val ch = frameFn(tSec)
            val base = f * 8
            for (c in 0 until 8) {
                data[base + c] = qByte(ch.getOrElse(c) { 0f })
            }
        }
        return SegAcousticProfile(
            numFrames = numFrames,
            hopMs = hopMs,
            originSec = originSec,
            data = data
        )
    }

    private fun chVec(
        vowel: Float = 0f,
        nasal: Float = 0f,
        obs: Float = 0f,
        stopCl: Float = 0f,
        glide: Float = 0f,
        voicing: Float = 0f,
        nasality: Float = 0f,
        sonority: Float = 0f
    ): FloatArray = floatArrayOf(vowel, nasal, obs, stopCl, glide, voicing, nasality, sonority)

    /**
     * Synthesizes a dynamic 3-formant cascade-resonator vowel/syllable waveform with smooth
     * time-varying F0/F1/F2/F3 and optional amplitude envelope.
     */
    private fun synthesizeDynamicKlattFloat(
        durMs: Int,
        sampleRate: Int = 16000,
        f0At: (Double) -> Double,
        f1At: (Double) -> Double,
        f2At: (Double) -> Double,
        f3At: (Double) -> Double = { 2850.0 },
        ampAt: (Double) -> Double = { 1.0 }
    ): FloatArray {
        val n = (sampleRate * durMs) / 1000
        val raw = DoubleArray(n)
        var phase = 0.0
        var y1_1 = 0.0; var y1_2 = 0.0
        var y2_1 = 0.0; var y2_2 = 0.0
        var y3_1 = 0.0; var y3_2 = 0.0
        var prevSrc = 0.0
        val fade = ((sampleRate * 10) / 1000).coerceAtLeast(1)

        for (i in 0 until n) {
            val frac = i.toDouble() / (n - 1).coerceAtLeast(1)
            val f0 = f0At(frac)
            phase += f0 / sampleRate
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

            val f1 = f1At(frac)
            val r1 = exp(-PI * 75.0 / sampleRate)
            val a1_1 = 2.0 * r1 * cos(2.0 * PI * f1 / sampleRate)
            val a1_2 = -r1 * r1
            val g1 = 1.0 - a1_1 - a1_2
            val s1 = g1 * src + a1_1 * y1_1 + a1_2 * y1_2
            y1_2 = y1_1; y1_1 = s1

            val f2 = f2At(frac)
            val r2 = exp(-PI * 105.0 / sampleRate)
            val a2_1 = 2.0 * r2 * cos(2.0 * PI * f2 / sampleRate)
            val a2_2 = -r2 * r2
            val g2 = 1.0 - a2_1 - a2_2
            val s2 = g2 * s1 + a2_1 * y2_1 + a2_2 * y2_2
            y2_2 = y2_1; y2_1 = s2

            val f3 = f3At(frac)
            val r3 = exp(-PI * 145.0 / sampleRate)
            val a3_1 = 2.0 * r3 * cos(2.0 * PI * f3 / sampleRate)
            val a3_2 = -r3 * r3
            val g3 = 1.0 - a3_1 - a3_2
            val s3 = g3 * s2 + a3_1 * y3_1 + a3_2 * y3_2
            y3_2 = y3_1; y3_1 = s3

            val env = when {
                i < fade -> i.toDouble() / fade
                i > n - fade -> (n - i).toDouble() / fade
                else -> 1.0
            } * ampAt(frac)
            raw[i] = s3 * env
        }
        val peak = raw.maxOfOrNull { abs(it) }?.coerceAtLeast(1e-6) ?: 1.0
        return FloatArray(n) { i -> (raw[i] / peak * 0.65).toFloat() }
    }

    private fun padSilence(pcm: FloatArray, leadMs: Int = 100, tailMs: Int = 100, sampleRate: Int = 16000): Pair<FloatArray, IntRange> {
        val lead = (sampleRate * leadMs) / 1000
        val tail = (sampleRate * tailMs) / 1000
        val out = FloatArray(lead + pcm.size + tail)
        val rng = Random(42)
        for (i in out.indices) {
            out[i] = ((rng.nextDouble() * 2.0 - 1.0) * 0.0005).toFloat()
        }
        pcm.copyInto(out, destinationOffset = lead)
        return out to (lead until (lead + pcm.size))
    }

    private fun writePcmWav(file: File, pcm: FloatArray, sampleRate: Int = 16000) {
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

    @Test
    fun nasalCodaRimesAnAngEnEngAreTrimmedToCleanOralMonophthongs() {
        val sr = 44100 // Canonical PhonAcq recording rate (decimates cleanly 4:1 to 11,025 Hz for Praat Burg LPC)
        data class NasalRimeCase(
            val label: String,
            val oralF1: Double,
            val oralF2: Double,
            val codaF1: Double,
            val codaF2: Double
        )
        val cases = listOf(
            NasalRimeCase("安(an)", oralF1 = 760.0, oralF2 = 1280.0, codaF1 = 310.0, codaF2 = 1760.0),
            NasalRimeCase("昂(ang)", oralF1 = 740.0, oralF2 = 1140.0, codaF1 = 300.0, codaF2 = 960.0),
            NasalRimeCase("恩(en)", oralF1 = 520.0, oralF2 = 1420.0, codaF1 = 365.0, codaF2 = 1680.0),
            NasalRimeCase("亨(eng)", oralF1 = 510.0, oralF2 = 1360.0, codaF1 = 355.0, codaF2 = 1080.0)
        )

        for (c in cases) {
            // 360ms syllable: 0..48% steady oral vowel, 48..68% anticipatory nasalized vowel, 68..100% nasal coda
            val raw = synthesizeDynamicKlattFloat(
                durMs = 360,
                sampleRate = sr,
                f0At = { 215.0 },
                f1At = { f ->
                    when {
                        f < 0.48 -> c.oralF1
                        f < 0.72 -> c.oralF1 + (c.codaF1 - c.oralF1) * ((f - 0.48) / 0.24)
                        else -> c.codaF1
                    }
                },
                f2At = { f ->
                    when {
                        f < 0.48 -> c.oralF2
                        f < 0.72 -> c.oralF2 + (c.codaF2 - c.oralF2) * ((f - 0.48) / 0.24)
                        else -> c.codaF2
                    }
                },
                ampAt = { f -> if (f > 0.72) 0.55 else 1.0 }
            )
            val (pcm, range) = padSilence(raw, leadMs = 100, tailMs = 100, sampleRate = sr)
            val segStartSec = range.first.toDouble() / sr
            val segDurSec = 0.360

            val profile = buildProfile(numFrames = 60, originSec = 0.005) { t ->
                val rel = (t - segStartSec) / segDurSec
                when {
                    rel < 0.0 || rel > 1.0 -> chVec(voicing = 0.05f, sonority = 0.05f)
                    rel < 0.48 -> chVec(vowel = 0.92f, nasal = 0.04f, voicing = 0.96f, nasality = 0.10f, sonority = 0.92f)
                    rel < 0.68 -> {
                        val u = ((rel - 0.48) / 0.20).toFloat()
                        chVec(
                            vowel = 0.85f - 0.40f * u,
                            nasal = 0.10f + 0.35f * u,
                            voicing = 0.95f,
                            nasality = 0.25f + 0.55f * u,
                            sonority = 0.85f - 0.10f * u
                        )
                    }
                    else -> chVec(vowel = 0.10f, nasal = 0.86f, voicing = 0.92f, nasality = 0.92f, sonority = 0.68f)
                }
            }

            val traj = FormantTrajectoryAndSpectrogramExtractor.extractSyllableFormantTrajectory(
                pcm = pcm,
                segStart = range.first,
                segEnd = range.last + 1,
                sampleRate = sr,
                syllableIndex = 0,
                syllableLabel = c.label,
                syllableMeanF0 = 215f,
                isHighRegister = true,
                isMidRegister = false,
                acousticProfile = profile
            )

            assertEquals(
                "Expected nasal-coda ${c.label} to classify as MONOPHTHONG with SegAcousticProfile, got ${traj.vowelType} (span=${traj.barkGlideSpan}, anchors=${traj.anchors.map { it.f1Hz to it.f2Hz }})",
                VowelGlideType.MONOPHTHONG,
                traj.vowelType
            )
            assertTrue(
                "Expected ${c.label} oral nucleusF1 near ${c.oralF1.toInt()} Hz, got ${traj.nucleusF1} Hz",
                abs(traj.nucleusF1 - c.oralF1) <= 95.0
            )
            assertTrue(
                "Expected ${c.label} oral nucleusF2 near ${c.oralF2.toInt()} Hz, got ${traj.nucleusF2} Hz",
                abs(traj.nucleusF2 - c.oralF2) <= 180.0
            )
            // Last anchor must stay before the nasal coda (~0.10 + 0.68*0.36 = 0.345s)
            assertTrue(
                "Expected ${c.label} right boundary trimmed before nasal coda (lastAnchor=${traj.anchors.last().timeSec}s)",
                traj.anchors.last().timeSec <= segStartSec + 0.265f
            )
        }
    }

    @Test
    fun progressiveNasalizationMaNaTrimsLeftOnsetWithoutOverTrimmingRightOralBody() {
        val sr = 16000
        // 360ms syllable: 0..22% m- nasal onset (290/1020 Hz), 22..100% oral [a] (750/1260 Hz)
        val raw = synthesizeDynamicKlattFloat(
            durMs = 360,
            sampleRate = sr,
            f0At = { 215.0 },
            f1At = { f -> if (f < 0.22) 290.0 else 750.0 },
            f2At = { f -> if (f < 0.22) 1020.0 else 1260.0 },
            ampAt = { f -> if (f < 0.22) 0.65 else 1.0 }
        )
        val (pcm, range) = padSilence(raw, leadMs = 100, tailMs = 100, sampleRate = sr)
        val segStartSec = range.first.toDouble() / sr
        val segDurSec = 0.360

        val profile = buildProfile(numFrames = 60, originSec = 0.005) { t ->
            val rel = (t - segStartSec) / segDurSec
            when {
                rel < 0.0 || rel > 1.0 -> chVec(voicing = 0.05f, sonority = 0.05f)
                rel < 0.22 -> chVec(vowel = 0.12f, nasal = 0.84f, voicing = 0.90f, nasality = 0.90f, sonority = 0.65f)
                rel < 0.50 -> chVec(vowel = 0.88f, nasal = 0.12f, voicing = 0.96f, nasality = 0.58f, sonority = 0.90f)
                else -> chVec(vowel = 0.94f, nasal = 0.04f, voicing = 0.96f, nasality = 0.18f, sonority = 0.92f)
            }
        }

        val traj = FormantTrajectoryAndSpectrogramExtractor.extractSyllableFormantTrajectory(
            pcm = pcm,
            segStart = range.first,
            segEnd = range.last + 1,
            sampleRate = sr,
            syllableIndex = 0,
            syllableLabel = "妈(ma)",
            syllableMeanF0 = 215f,
            isHighRegister = true,
            isMidRegister = false,
            acousticProfile = profile
        )

        assertEquals(VowelGlideType.MONOPHTHONG, traj.vowelType)
        assertTrue("Expected m- onset trimmed (firstAnchor=${traj.anchors.first().timeSec}s)", traj.anchors.first().timeSec >= segStartSec + 0.075f)
        assertTrue("Expected right oral vowel body preserved (lastAnchor=${traj.anchors.last().timeSec}s)", traj.anchors.last().timeSec >= segStartSec + 0.28f)
        assertTrue("Expected oral [a] F1 near 750 Hz, got ${traj.nucleusF1}", abs(traj.nucleusF1 - 750) <= 90)
    }

    @Test
    fun cleanMonophthongsDiphthongsAndTriphthongAreProtectedFromOverTrimming() {
        val sr = 16000
        // 1. Clean monophthong [a]
        val aRaw = synthesizeDynamicKlattFloat(
            durMs = 320, sampleRate = sr, f0At = { 215.0 }, f1At = { 760.0 }, f2At = { 1260.0 }
        )
        val (aPcm, aRange) = padSilence(aRaw, sampleRate = sr)
        val aStartSec = aRange.first.toDouble() / sr
        val cleanProfile = buildProfile(numFrames = 60, originSec = 0.005) { t ->
            val rel = (t - aStartSec) / 0.320
            if (rel in 0.0..1.0) chVec(vowel = 0.94f, nasal = 0.03f, voicing = 0.96f, nasality = 0.06f, sonority = 0.92f)
            else chVec(voicing = 0.05f, sonority = 0.05f)
        }
        val aClassic = FormantTrajectoryAndSpectrogramExtractor.extractSyllableFormantTrajectory(
            aPcm, aRange.first, aRange.last + 1, sr, 0, "阿", 215f, true, false, null
        )
        val aNeural = FormantTrajectoryAndSpectrogramExtractor.extractSyllableFormantTrajectory(
            aPcm, aRange.first, aRange.last + 1, sr, 0, "阿", 215f, true, false, cleanProfile
        )
        assertEquals(VowelGlideType.MONOPHTHONG, aNeural.vowelType)
        assertTrue("Clean [a] F1 drift must be tiny: classic=${aClassic.nucleusF1}, neural=${aNeural.nucleusF1}", abs(aNeural.nucleusF1 - aClassic.nucleusF1) <= 30)
        assertTrue("Clean [a] F2 drift must be tiny: classic=${aClassic.nucleusF2}, neural=${aNeural.nucleusF2}", abs(aNeural.nucleusF2 - aClassic.nucleusF2) <= 40)

        // 2. Clean diphthong [ai] with high glide probability on offglide [i]
        val aiRaw = synthesizeDynamicKlattFloat(
            durMs = 360,
            sampleRate = sr,
            f0At = { t -> 230.0 - 15.0 * t },
            f1At = { t -> 770.0 + (310.0 - 770.0) * t },
            f2At = { t -> 1260.0 + (2260.0 - 1260.0) * t }
        )
        val (aiPcm, aiRange) = padSilence(aiRaw, sampleRate = sr)
        val aiStartSec = aiRange.first.toDouble() / sr
        val aiProfile = buildProfile(numFrames = 62, originSec = 0.005) { t ->
            val rel = (t - aiStartSec) / 0.360
            when {
                rel < 0.0 || rel > 1.0 -> chVec(voicing = 0.05f, sonority = 0.05f)
                rel < 0.65 -> chVec(vowel = 0.90f, glide = 0.06f, nasal = 0.03f, voicing = 0.96f, nasality = 0.06f, sonority = 0.92f)
                else -> chVec(vowel = 0.35f, glide = 0.58f, nasal = 0.03f, voicing = 0.94f, nasality = 0.06f, sonority = 0.82f)
            }
        }
        val aiNeural = FormantTrajectoryAndSpectrogramExtractor.extractSyllableFormantTrajectory(
            aiPcm, aiRange.first, aiRange.last + 1, sr, 0, "哀", 220f, true, false, aiProfile
        )
        assertEquals(
            "Expected [ai] with glide offglide to stay DIPHTHONG, got ${aiNeural.vowelType} (span=${aiNeural.barkGlideSpan})",
            VowelGlideType.DIPHTHONG,
            aiNeural.vowelType
        )

        // 3. Clean triphthong [iau] with high glide probability at both ends
        val iauRaw = synthesizeDynamicKlattFloat(
            durMs = 420,
            sampleRate = sr,
            f0At = { 220.0 },
            f1At = { t -> if (t < 0.5) 310.0 + (760.0 - 310.0) * (t / 0.5) else 760.0 + (340.0 - 760.0) * ((t - 0.5) / 0.5) },
            f2At = { t -> if (t < 0.5) 2260.0 + (1320.0 - 2260.0) * (t / 0.5) else 1320.0 + (820.0 - 1320.0) * ((t - 0.5) / 0.5) }
        )
        val (iauPcm, iauRange) = padSilence(iauRaw, sampleRate = sr)
        val iauStartSec = iauRange.first.toDouble() / sr
        val iauProfile = buildProfile(numFrames = 70, originSec = 0.005) { t ->
            val rel = (t - iauStartSec) / 0.420
            when {
                rel < 0.0 || rel > 1.0 -> chVec(voicing = 0.05f, sonority = 0.05f)
                rel < 0.22 || rel > 0.78 -> chVec(vowel = 0.42f, glide = 0.50f, nasal = 0.03f, voicing = 0.94f, nasality = 0.05f, sonority = 0.84f)
                else -> chVec(vowel = 0.92f, glide = 0.05f, nasal = 0.03f, voicing = 0.96f, nasality = 0.06f, sonority = 0.92f)
            }
        }
        val iauNeural = FormantTrajectoryAndSpectrogramExtractor.extractSyllableFormantTrajectory(
            iauPcm, iauRange.first, iauRange.last + 1, sr, 0, "腰", 220f, true, false, iauProfile
        )
        assertEquals(
            "Expected [iau] to remain TRIPHTHONG with SegAcousticProfile, got ${iauNeural.vowelType} (span=${iauNeural.barkGlideSpan})",
            VowelGlideType.TRIPHTHONG,
            iauNeural.vowelType
        )
    }

    @Test
    fun medialGlidePlusNasalCodaIanPreservesMedialDiphthongAfterTrimmingNasalCoda() {
        val sr = 16000
        // 420ms [i -> ɛ -> n]: 0..64% genuine glide [i(310,2260) -> ɛ(640,1620)], 64..100% nasal coda [n(310,1750)]
        val raw = synthesizeDynamicKlattFloat(
            durMs = 420,
            sampleRate = sr,
            f0At = { 215.0 },
            f1At = { f ->
                when {
                    f < 0.64 -> 310.0 + (640.0 - 310.0) * (f / 0.64)
                    f < 0.78 -> 640.0 + (310.0 - 640.0) * ((f - 0.64) / 0.14)
                    else -> 310.0
                }
            },
            f2At = { f ->
                when {
                    f < 0.64 -> 2260.0 + (1620.0 - 2260.0) * (f / 0.64)
                    else -> 1620.0 + (1750.0 - 1620.0) * ((f - 0.64) / 0.36)
                }
            },
            ampAt = { f -> if (f > 0.72) 0.55 else 1.0 }
        )
        val (pcm, range) = padSilence(raw, sampleRate = sr)
        val startSec = range.first.toDouble() / sr
        val profile = buildProfile(numFrames = 70, originSec = 0.005) { t ->
            val rel = (t - startSec) / 0.420
            when {
                rel < 0.0 || rel > 1.0 -> chVec(voicing = 0.05f, sonority = 0.05f)
                rel < 0.25 -> chVec(vowel = 0.52f, glide = 0.42f, nasal = 0.03f, voicing = 0.95f, nasality = 0.06f, sonority = 0.86f)
                rel < 0.62 -> chVec(vowel = 0.92f, glide = 0.04f, nasal = 0.05f, voicing = 0.96f, nasality = 0.12f, sonority = 0.92f)
                rel < 0.74 -> chVec(vowel = 0.48f, nasal = 0.42f, voicing = 0.94f, nasality = 0.72f, sonority = 0.78f)
                else -> chVec(vowel = 0.08f, nasal = 0.88f, voicing = 0.92f, nasality = 0.94f, sonority = 0.66f)
            }
        }

        val traj = FormantTrajectoryAndSpectrogramExtractor.extractSyllableFormantTrajectory(
            pcm = pcm,
            segStart = range.first,
            segEnd = range.last + 1,
            sampleRate = sr,
            syllableIndex = 0,
            syllableLabel = "烟(ian)",
            syllableMeanF0 = 215f,
            isHighRegister = true,
            isMidRegister = false,
            acousticProfile = profile
        )

        assertEquals(
            "Expected [ian] to preserve genuine medial glide [i->ɛ] as DIPHTHONG after trimming -n, got ${traj.vowelType} (span=${traj.barkGlideSpan})",
            VowelGlideType.DIPHTHONG,
            traj.vowelType
        )
        assertTrue(
            "Expected -n coda trimmed off [ian] right boundary (lastAnchor=${traj.anchors.last().timeSec}s)",
            traj.anchors.last().timeSec <= startSec + 0.305f
        )
    }

    @Test
    fun tbuRefinementStripsOnsetsMNLAndAspirationWhileStrictlyPreservingVoicedNasalCodaTone() {
        val sr = 16000
        val hopSize = 160 // 10ms
        val frameSize = 640 // 40ms -> center(f) = (f * 160 + 320) / 16000 = f * 0.010 + 0.020

        // Case A: pʰ aspirated onset (frames 0..3: center 0.020..0.050s) + m-/n- nasal onset (frames 4..7: 0.060..0.090s)
        // + vowel (frames 8..21: 0.100..0.230s) + voiced -n coda (frames 22..29: 0.240..0.310s) + closure (frames 30..32: 0.320..0.340s)
        val allFrames = (0..32).toList()
        val profile = buildProfile(numFrames = 45, originSec = 0.005) { t ->
            when {
                t < 0.056 -> chVec(vowel = 0.05f, obs = 0.68f, voicing = 0.42f, sonority = 0.22f)
                t < 0.096 -> chVec(vowel = 0.08f, nasal = 0.85f, voicing = 0.90f, nasality = 0.90f, sonority = 0.64f)
                t < 0.236 -> chVec(vowel = 0.92f, nasal = 0.05f, voicing = 0.96f, nasality = 0.12f, sonority = 0.92f)
                t < 0.312 -> chVec(vowel = 0.08f, nasal = 0.86f, voicing = 0.92f, nasality = 0.92f, sonority = 0.70f)
                else -> chVec(stopCl = 0.60f, voicing = 0.10f, sonority = 0.08f)
            }
        }

        val refined = AcousticAnalyzer.refineToneCoreFramesWithProfile(
            candidateFrameIndices = allFrames,
            profile = profile,
            hopSize = hopSize,
            frameSize = frameSize,
            sampleRate = sr,
            isShortTone = false
        )
        assertNotNull(refined)
        assertEquals("Expected pʰ and m-/n- onsets stripped to rime start frame 8", 8, refined!!.first())
        assertEquals("CRITICAL TBU RULE: voiced nasal coda frames 22..29 MUST be fully preserved!", 29, refined.last())
        assertTrue("Expected all nasal coda frames 22..29 retained", (22..29).all { it in refined })

        // Case B: lateral l- onset (frames 0..4: center 0.020..0.060s) + vowel (frames 5..20: 0.070..0.220s)
        val latFrames = (0..20).toList()
        val latProfile = buildProfile(numFrames = 30, originSec = 0.005) { t ->
            if (t < 0.066) chVec(vowel = 0.10f, glide = 0.80f, voicing = 0.90f, sonority = 0.72f)
            else chVec(vowel = 0.92f, glide = 0.04f, voicing = 0.96f, sonority = 0.92f)
        }
        val latRefined = AcousticAnalyzer.refineToneCoreFramesWithProfile(
            candidateFrameIndices = latFrames,
            profile = latProfile,
            hopSize = hopSize,
            frameSize = frameSize,
            sampleRate = sr,
            isShortTone = false
        )
        assertNotNull(latRefined)
        assertEquals("Expected lateral l- onset stripped to vowel frame 5", 5, latRefined!!.first())
        assertEquals(20, latRefined.last())
    }

    @Test
    fun checkedToneStopClosureEvidenceAndCreakyVowelCoreGatingWorkAsDesigned() {
        val sr = 16000
        val hopSize = 160
        val frameSize = 640

        // 1. Checked-tone post-voiced stop closure evidence at +10..+40ms after frame 12 (center = 0.140s)
        val stopProfile = buildProfile(numFrames = 30, originSec = 0.005) { t ->
            when {
                t < 0.145 -> chVec(vowel = 0.90f, voicing = 0.95f, sonority = 0.90f)
                t in 0.145..0.195 -> chVec(stopCl = 0.72f, voicing = 0.10f, sonority = 0.10f)
                else -> chVec(voicing = 0.05f, sonority = 0.05f)
            }
        }
        assertTrue(
            AcousticAnalyzer.hasPostVoicedStopClosureEvidence(
                profile = stopProfile,
                lastVoicedFrameIdx = 12,
                hopSize = hopSize,
                frameSize = frameSize,
                sampleRate = sr
            )
        )

        val openProfile = buildProfile(numFrames = 30, originSec = 0.005) {
            chVec(vowel = 0.85f, stopCl = 0.05f, voicing = 0.90f, sonority = 0.85f)
        }
        assertFalse(
            AcousticAnalyzer.hasPostVoicedStopClosureEvidence(
                profile = openProfile,
                lastVoicedFrameIdx = 12,
                hopSize = hopSize,
                frameSize = frameSize,
                sampleRate = sr
            )
        )

        // 2. Creaky voice vowel-core gating: 30 voiced frames, creaky episode in frames 10..15
        val nFrames = 30
        val voiced = BooleanArray(nFrames) { true }
        val f0 = FloatArray(nFrames) { f -> if (f in 10..15) (if (f % 2 == 0) 95f else 125f) else 200f }
        val acf = FloatArray(nFrames) { f -> if (f in 10..15) 0.54f else 0.90f }
        val rms = FloatArray(nFrames) { 0.5f }
        val sub = FloatArray(nFrames) { f -> if (f in 10..15) 1.05f else 0.40f }

        // When frames 10..15 are inside neural vowel core -> episode detected
        val vowelCoreProfile = buildProfile(numFrames = 40, originSec = 0.005) {
            chVec(vowel = 0.88f, voicing = 0.90f, sonority = 0.85f)
        }
        val creakInside = AcousticAnalyzer.detectSustainedVowelCoreCreak(
            frameIsVoicedSeq = voiced,
            framePitchHz = f0,
            frameMaxAcf = acf,
            frameRmsArr = rms,
            frameSubharmonicRatio = sub,
            maxVoicedFrameRms = 0.5f,
            medianF0 = 200f,
            jitterPercent = 4.5f,
            shimmerPercent = 12.0f,
            acousticProfile = vowelCoreProfile,
            hopSize = hopSize,
            frameSize = frameSize,
            sampleRate = sr
        )
        assertTrue("Expected creaky episode inside neural vowel core, got $creakInside", creakInside >= 1)

        // When frames 10..15 are non-vowel consonant/closure (p_vowel=0.12) while other frames are vowel -> gated out
        val nonVowelCreakProfile = buildProfile(numFrames = 40, originSec = 0.005) { t ->
            val f = ((t - 0.020) / 0.010).roundToInt()
            if (f in 10..15) chVec(vowel = 0.12f, obs = 0.65f, voicing = 0.40f, sonority = 0.25f)
            else chVec(vowel = 0.90f, voicing = 0.92f, sonority = 0.88f)
        }
        val creakOutside = AcousticAnalyzer.detectSustainedVowelCoreCreak(
            frameIsVoicedSeq = voiced,
            framePitchHz = f0,
            frameMaxAcf = acf,
            frameRmsArr = rms,
            frameSubharmonicRatio = sub,
            maxVoicedFrameRms = 0.5f,
            medianF0 = 200f,
            jitterPercent = 4.5f,
            shimmerPercent = 12.0f,
            acousticProfile = nonVowelCreakProfile,
            hopSize = hopSize,
            frameSize = frameSize,
            sampleRate = sr
        )
        assertEquals("Non-vowel frames must not trigger vowel-core creaky breaks", 0, creakOutside)
    }

    @Test
    fun lowConfidenceProfileAndNoNativeLibraryDegradeGracefullyToClassicDsp() {
        val sr = 16000
        val raw = synthesizeDynamicKlattFloat(
            durMs = 300, sampleRate = sr, f0At = { 210.0 }, f1At = { 740.0 }, f2At = { 1250.0 }
        )
        val (pcm, range) = padSilence(raw, sampleRate = sr)
        val startSec = range.first.toDouble() / sr
        val endSec = (range.last + 1).toDouble() / sr

        // Low neural confidence profile (p_vowel <= 0.30 -> C_nn == 0 < 0.25)
        val lowConfProfile = buildProfile(numFrames = 55, originSec = 0.005) {
            chVec(vowel = 0.28f, nasal = 0.85f, voicing = 0.40f, nasality = 0.90f, sonority = 0.30f)
        }
        assertEquals(0f, FormantTrajectoryAndSpectrogramExtractor.computeNeuralSyllableConfidence(null, startSec, endSec), 1e-6f)
        assertTrue(
            FormantTrajectoryAndSpectrogramExtractor.computeNeuralSyllableConfidence(lowConfProfile, startSec, endSec) < 0.25f
        )

        val classicTraj = FormantTrajectoryAndSpectrogramExtractor.extractSyllableFormantTrajectory(
            pcm, range.first, range.last + 1, sr, 0, "阿", 210f, true, false, null
        )
        val gatedTraj = FormantTrajectoryAndSpectrogramExtractor.extractSyllableFormantTrajectory(
            pcm, range.first, range.last + 1, sr, 0, "阿", 210f, true, false, lowConfProfile
        )
        assertEquals("Low-confidence profile must fall back identically to classic DSP", classicTraj, gatedTraj)

        // End-to-end WAV analysis degrades cleanly in both AUTO and CLASSIC modes without native library
        val wav = File(tempDir, "fallback_single.wav")
        writePcmWav(wav, pcm, sr)
        val resClassic = AcousticAnalyzer.analyzeByGender(wav, "女", 1, segmentLabels = listOf("阿"), engineMode = AcousticEngineMode.CLASSIC)
        val resAuto = AcousticAnalyzer.analyzeByGender(wav, "女", 1, segmentLabels = listOf("阿"), engineMode = AcousticEngineMode.AUTO)
        assertNotNull(resClassic)
        assertNotNull(resAuto)
        assertTrue(resClassic!!.isValidVoiced)
        assertTrue(resAuto!!.isValidVoiced)
        assertEquals(1, resAuto.segments.size)
        assertEquals(VowelGlideType.MONOPHTHONG, resAuto.formantTrajectories.first().vowelType)
    }

    @Test
    fun shortNasalRimeHits45msGuardrailAndAppliesOralPurityConfidenceAndNeuralNasalDrop() {
        val sr = 16000
        // Short 130ms [an] where anticipatory nasalization begins at 35% so the 45ms min-core guardrail
        // keeps a valid oral span while tail anchors have rising nasality and oral-purity downweighting.
        val raw = synthesizeDynamicKlattFloat(
            durMs = 130,
            sampleRate = sr,
            f0At = { 215.0 },
            f1At = { f -> if (f < 0.35) 750.0 else 750.0 + (320.0 - 750.0) * ((f - 0.35) / 0.65) },
            f2At = { f -> if (f < 0.35) 1260.0 else 1260.0 + (1760.0 - 1260.0) * ((f - 0.35) / 0.65) },
            ampAt = { f -> if (f > 0.70) 0.60 else 1.0 }
        )
        val (pcm, range) = padSilence(raw, leadMs = 100, tailMs = 100, sampleRate = sr)
        val startSec = range.first.toDouble() / sr

        val profile = buildProfile(numFrames = 40, originSec = 0.005) { t ->
            val rel = (t - startSec) / 0.130
            when {
                rel < 0.0 || rel > 1.0 -> chVec(voicing = 0.05f, sonority = 0.05f)
                rel < 0.32 -> chVec(vowel = 0.92f, nasal = 0.04f, voicing = 0.96f, nasality = 0.08f, sonority = 0.92f)
                rel < 0.68 -> {
                    val u = ((rel - 0.32) / 0.36).toFloat()
                    chVec(
                        vowel = 0.85f - 0.55f * u,
                        nasal = 0.10f + 0.60f * u,
                        voicing = 0.95f,
                        nasality = 0.25f + 0.65f * u,
                        sonority = 0.85f - 0.15f * u
                    )
                }
                else -> chVec(vowel = 0.08f, nasal = 0.88f, voicing = 0.92f, nasality = 0.94f, sonority = 0.66f)
            }
        }

        val traj = FormantTrajectoryAndSpectrogramExtractor.extractSyllableFormantTrajectory(
            pcm = pcm,
            segStart = range.first,
            segEnd = range.last + 1,
            sampleRate = sr,
            syllableIndex = 0,
            syllableLabel = "短安",
            syllableMeanF0 = 215f,
            isHighRegister = true,
            isMidRegister = false,
            acousticProfile = profile
        )

        assertTrue("Short nasal rime must never collapse to emptyFallback", traj.anchors.size == 9 && traj.nucleusF1 > 0)
        assertEquals(VowelGlideType.MONOPHTHONG, traj.vowelType)
        assertTrue(
            "Expected clean oral [a] nucleusF1 from front-mid [1..5], got ${traj.nucleusF1}",
            traj.nucleusF1 >= 600
        )
        assertTrue(
            "Expected oral-purity confidence downweighting on more nasalized tail vs clean onset",
            traj.anchors.last().confidence <= traj.anchors[1].confidence + 0.05f
        )
    }
}
