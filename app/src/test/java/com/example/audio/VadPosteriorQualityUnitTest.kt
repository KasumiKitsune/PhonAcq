package com.example.audio

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class VadPosteriorQualityUnitTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("phonacq_vad_quality_test").toFile()
        SpeechQualityEvaluator.clearCache()
    }

    @After
    fun tearDown() {
        SpeechQualityEvaluator.clearCache()
        tempDir.deleteRecursively()
    }

    private fun probByte(p: Float): Byte {
        return (p.coerceIn(0f, 1f) * 255f).toInt().toByte()
    }

    private fun buildPosteriors(
        totalMs: Int,
        pVadFn: (Int) -> Float,
        pObsFn: (Int) -> Float = { 0f },
        pStopClFn: (Int) -> Float = { 0f },
        rawSegments: List<NeuralVadSegment>,
        globalNoiseFloorDb: Double = -55.0
    ): NeuralVadPosteriors {
        val numFrames = (totalMs / 10).coerceAtLeast(1)
        val pVad = ByteArray(numFrames) { f -> probByte(pVadFn(f)) }
        val pObs = ByteArray(numFrames) { f -> probByte(pObsFn(f)) }
        val pStop = ByteArray(numFrames) { f -> probByte(pStopClFn(f)) }
        return NeuralVadPosteriors(
            hopMs = 10,
            numFrames = numFrames,
            durationSec = totalMs / 1000.0,
            pVad = pVad,
            pObstruent = pObs,
            pStopCl = pStop,
            rawSegments = rawSegments,
            globalNoiseFloorDb = globalNoiseFloorDb,
            modelTag = "synthetic-vadnet-v2"
        )
    }

    private fun generateRoomTone(ms: Int, amp: Int = 35, sampleRate: Int = 16000, seed: Int = 11): ShortArray {
        val rng = Random(seed)
        val n = (sampleRate * ms) / 1000
        return ShortArray(n) { rng.nextInt(-amp, amp + 1).toShort() }
    }

    private fun generateVowel(
        ms: Int,
        peakAmp: Int = 8800,
        f0Hz: Double = 175.0,
        sampleRate: Int = 16000,
        fadeInMs: Int = 15,
        fadeOutMs: Int = 15
    ): ShortArray {
        val n = (sampleRate * ms) / 1000
        val fadeInSamples = (sampleRate * fadeInMs) / 1000
        val fadeOutSamples = (sampleRate * fadeOutMs) / 1000
        return ShortArray(n) { i ->
            val t = i.toDouble() / sampleRate
            val wave = 0.65 * sin(2.0 * PI * f0Hz * t) +
                0.25 * sin(2.0 * PI * 2.0 * f0Hz * t) +
                0.10 * sin(2.0 * PI * 3.0 * f0Hz * t)
            val env = when {
                fadeInSamples > 0 && i < fadeInSamples -> i.toDouble() / fadeInSamples
                fadeOutSamples > 0 && i > n - fadeOutSamples -> (n - i).toDouble() / fadeOutSamples
                else -> 1.0
            }.coerceIn(0.0, 1.0)
            (wave * peakAmp * env).toInt().coerceIn(-32767, 32767).toShort()
        }
    }

    private fun generateFricative(
        ms: Int,
        peakAmp: Int = 2600,
        sampleRate: Int = 16000,
        rampInMs: Int = 0,
        seed: Int = 77
    ): ShortArray {
        val rng = Random(seed)
        val n = (sampleRate * ms) / 1000
        val rampSamples = (sampleRate * rampInMs) / 1000
        return ShortArray(n) { i ->
            val t = i.toDouble() / sampleRate
            val carrier = sin(2.0 * PI * 5400.0 * t)
            val hiss = (rng.nextDouble() * 2.0 - 1.0) * 0.55 + carrier * 0.45
            val env = if (rampSamples > 0 && i < rampSamples) {
                0.15 + 0.85 * (i.toDouble() / rampSamples)
            } else {
                1.0
            }
            (hiss * peakAmp * env).toInt().coerceIn(-32767, 32767).toShort()
        }
    }

    private fun writePcmWav(file: File, samples: ShortArray, sampleRate: Int = 16000) {
        val dataSize = samples.size * 2
        val bb = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + dataSize)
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
        bb.putInt(dataSize)
        for (s in samples) bb.putShort(s)
        file.writeBytes(bb.array())
    }

    @Test
    fun `healthy voiceless fricative onset with 40ms safety margin is never misclassified as onset truncation`() {
        val sr = 16000
        // 40ms silence (used to fail when VadNetV2 added 25ms padding, shrinking margin to 15ms <= 20ms)
        // + 90ms [s/ɕ/f] fricative + 280ms vowel + 140ms trailing silence = 550ms
        val pcm = generateRoomTone(40, amp = 35, sampleRate = sr) +
            generateFricative(90, peakAmp = 2400, sampleRate = sr, rampInMs = 20) +
            generateVowel(280, peakAmp = 9000, sampleRate = sr) +
            generateRoomTone(140, amp = 35, sampleRate = sr)

        val posteriors = buildPosteriors(
            totalMs = 550,
            pVadFn = { f -> if (f in 13..40) 0.92f else 0.03f },
            pObsFn = { f -> if (f in 4..12) 0.88f else 0.02f },
            rawSegments = listOf(NeuralVadSegment(0.040, 0.410))
        )

        val report = SpeechQualityEvaluator.evaluateWithPosteriors(pcm, sr, posteriors = posteriors)
        assertEquals("正常", report.primaryStatus)
        assertEquals(QualitySubReason.NONE, report.qualitySubReason)
        assertTrue("Expected unpadded 40ms margin >= 35, got ${report.onsetMarginMs}", report.onsetMarginMs >= 35)
    }

    @Test
    fun `healthy soft-ramp fricative onset near start is not misclassified as fricative cut`() {
        val sr = 16000
        // Soft natural fricative ramp starting gently at frame 0 (p_obstruent[0] < 0.25, HF ramps up >= 12 dB)
        val pcm = generateFricative(100, peakAmp = 2800, sampleRate = sr, rampInMs = 30) +
            generateVowel(280, peakAmp = 9000, sampleRate = sr) +
            generateRoomTone(140, amp = 35, sampleRate = sr)

        val posteriors = buildPosteriors(
            totalMs = 520,
            pVadFn = { f -> if (f in 10..37) 0.90f else 0.04f },
            pObsFn = { f ->
                when (f) {
                    0 -> 0.14f
                    1 -> 0.35f
                    in 2..9 -> 0.88f
                    else -> 0.02f
                }
            },
            rawSegments = listOf(NeuralVadSegment(0.010, 0.380))
        )

        val report = SpeechQualityEvaluator.evaluateWithPosteriors(pcm, sr, posteriors = posteriors)
        assertEquals("正常", report.primaryStatus)
        assertEquals(QualitySubReason.NONE, report.qualitySubReason)
    }

    @Test
    fun `abrupt mid-fricative onset cut is detected as onset truncation with ONSET_FRICATIVE_CUT`() {
        val sr = 16000
        // Fricative already at full plateau at sample 0 -> speaker started before pressing record
        val pcm = generateFricative(80, peakAmp = 2800, sampleRate = sr, rampInMs = 0) +
            generateVowel(280, peakAmp = 9000, sampleRate = sr) +
            generateRoomTone(150, amp = 35, sampleRate = sr)

        val posteriors = buildPosteriors(
            totalMs = 510,
            pVadFn = { f -> if (f in 8..35) 0.92f else 0.05f },
            pObsFn = { f -> if (f in 0..7) 0.86f else 0.02f },
            rawSegments = listOf(NeuralVadSegment(0.0, 0.360))
        )

        val report = SpeechQualityEvaluator.evaluateWithPosteriors(pcm, sr, posteriors = posteriors)
        assertEquals("开头截断", report.primaryStatus)
        assertEquals(QualitySubReason.ONSET_FRICATIVE_CUT, report.qualitySubReason)
        assertTrue(SpeechQualityEvaluator.isBlockingForAutoAdvance(report.primaryStatus))
    }

    @Test
    fun `desk bump or cough in silence gap does not pollute steady noise floor and reports TRANSIENT_BUMP_OR_COUGH`() {
        val sr = 16000
        val cleanGap1 = generateRoomTone(120, amp = 30, sampleRate = sr, seed = 1)
        // 60ms desk bump / cough burst (~7000 amp) in leading silence
        val deskBump = ShortArray((sr * 60) / 1000) { i ->
            val env = sin(PI * i / ((sr * 60) / 1000))
            (7200.0 * env * sin(2.0 * PI * 320.0 * i / sr)).toInt().toShort()
        }
        val cleanGap2 = generateRoomTone(120, amp = 30, sampleRate = sr, seed = 2)
        val vowel = generateVowel(320, peakAmp = 9500, sampleRate = sr)
        val tailGap = generateRoomTone(150, amp = 30, sampleRate = sr, seed = 3)
        val pcm = cleanGap1 + deskBump + cleanGap2 + vowel + tailGap

        // Speech is 300..620ms; bump is 120..180ms (outside S_core U S_prot)
        val posteriors = buildPosteriors(
            totalMs = 770,
            pVadFn = { f -> if (f in 30..61) 0.92f else 0.03f },
            pObsFn = { 0.02f },
            rawSegments = listOf(NeuralVadSegment(0.300, 0.620))
        )

        val report = SpeechQualityEvaluator.evaluateWithPosteriors(pcm, sr, posteriors = posteriors)
        assertTrue(report.snrReliable)
        assertTrue("Steady noise floor should remain unpolluted (< -50 dBFS), got ${report.noiseFloorDbfs}", report.noiseFloorDbfs < -50f)
        assertTrue("SNR relative to steady noise floor should stay high (> 25 dB), got ${report.snrDb}", report.snrDb > 25f)
        assertTrue("Expected transientEventCount >= 1, got ${report.transientEventCount}", report.transientEventCount >= 1)
        assertEquals(QualitySubReason.TRANSIENT_BUMP_OR_COUGH, report.qualitySubReason)
        assertEquals("底噪偏高", report.primaryStatus)
    }

    @Test
    fun `continuous steady ambient noise reports AMBIENT_STEADY_NOISE with reliable SNR`() {
        val sr = 16000
        // Loud room fan noise (~1100 amp -> ~-34 dBFS) + moderate speech (~4500 amp -> ~-21 dBFS, SNR ~13 dB)
        val noiseLead = generateRoomTone(180, amp = 1100, sampleRate = sr, seed = 10)
        val speechNoise = generateRoomTone(320, amp = 1100, sampleRate = sr, seed = 11)
        val vowel = generateVowel(320, peakAmp = 4500, sampleRate = sr)
        val mixedSpeech = ShortArray(vowel.size) { i ->
            (vowel[i].toInt() + speechNoise[i].toInt()).coerceIn(-32767, 32767).toShort()
        }
        val noiseTail = generateRoomTone(180, amp = 1100, sampleRate = sr, seed = 12)
        val pcm = noiseLead + mixedSpeech + noiseTail

        val posteriors = buildPosteriors(
            totalMs = 680,
            pVadFn = { f -> if (f in 18..49) 0.90f else 0.04f },
            rawSegments = listOf(NeuralVadSegment(0.180, 0.500))
        )

        val report = SpeechQualityEvaluator.evaluateWithPosteriors(pcm, sr, posteriors = posteriors)
        assertTrue(report.snrReliable)
        assertEquals("底噪偏高", report.primaryStatus)
        assertEquals(QualitySubReason.AMBIENT_STEADY_NOISE, report.qualitySubReason)
    }

    @Test
    fun `tight word without long silence sets snrReliable false and does not falsely flag high noise`() {
        val sr = 16000
        // Tightly trimmed word: only 40ms lead + 360ms vowel + 40ms tail -> protected zone +/-30ms leaves < 80ms steady frames
        val pcm = generateRoomTone(40, amp = 35, sampleRate = sr, seed = 21) +
            generateVowel(360, peakAmp = 9000, sampleRate = sr, fadeInMs = 20, fadeOutMs = 20) +
            generateRoomTone(40, amp = 35, sampleRate = sr, seed = 22)

        // Simulate P10 globalNoiseFloorDb contaminated by speech fade-in/out (-32 dBFS)
        val posteriors = buildPosteriors(
            totalMs = 440,
            pVadFn = { f -> if (f in 4..39) 0.91f else 0.06f },
            rawSegments = listOf(NeuralVadSegment(0.040, 0.400)),
            globalNoiseFloorDb = -32.0
        )

        val report = SpeechQualityEvaluator.evaluateWithPosteriors(pcm, sr, posteriors = posteriors)
        assertFalse("Expected snrReliable == false when steady silence < 80ms", report.snrReliable)
        assertEquals("正常", report.primaryStatus)
        assertFalse(report.allIssues.contains("底噪偏高"))
    }

    @Test
    fun `mechanical button press and release clicks at edges do not trigger onset or offset truncation`() {
        val sr = 16000
        // 10ms loud mechanical button click at t=0..10ms, 40ms quiet, 300ms vowel, 40ms quiet, 10ms release click at EOF
        val pressClick = ShortArray((sr * 10) / 1000) { i ->
            (5500.0 * sin(2.0 * PI * 900.0 * i / sr)).toInt().toShort()
        }
        val releaseClick = ShortArray((sr * 10) / 1000) { i ->
            (5200.0 * sin(2.0 * PI * 850.0 * i / sr)).toInt().toShort()
        }
        val pcm = pressClick +
            generateRoomTone(50, amp = 30, sampleRate = sr, seed = 31) +
            generateVowel(300, peakAmp = 9000, sampleRate = sr) +
            generateRoomTone(50, amp = 30, sampleRate = sr, seed = 32) +
            releaseClick

        // VadNetV2 assigns low speech & obstruent probabilities to button clicks
        val posteriors = buildPosteriors(
            totalMs = 420,
            pVadFn = { f -> if (f in 6..35) 0.92f else 0.04f },
            pObsFn = { 0.03f },
            rawSegments = listOf(NeuralVadSegment(0.060, 0.360))
        )

        val report = SpeechQualityEvaluator.evaluateWithPosteriors(pcm, sr, posteriors = posteriors)
        assertEquals("正常", report.primaryStatus)
        assertEquals(QualitySubReason.NONE, report.qualitySubReason)
        assertEquals(0, report.transientEventCount)
    }

    @Test
    fun `offset truncation distinguishes OFFSET_FRICATIVE_CUT and OFFSET_SONORANT_CUT`() {
        val sr = 16000
        // 1. Offset fricative cut
        val pcmFric = generateRoomTone(140, amp = 30, sampleRate = sr) +
            generateVowel(240, peakAmp = 9000, sampleRate = sr) +
            generateFricative(80, peakAmp = 2600, sampleRate = sr)
        val postFric = buildPosteriors(
            totalMs = 460,
            pVadFn = { f -> if (f in 14..37) 0.90f else 0.04f },
            pObsFn = { f -> if (f in 38..45) 0.82f else 0.02f },
            rawSegments = listOf(NeuralVadSegment(0.140, 0.460))
        )
        val repFric = SpeechQualityEvaluator.evaluateWithPosteriors(pcmFric, sr, posteriors = postFric)
        assertEquals("收尾截断", repFric.primaryStatus)
        assertEquals(QualitySubReason.OFFSET_FRICATIVE_CUT, repFric.qualitySubReason)

        // 2. Offset sonorant cut
        val pcmSon = generateRoomTone(140, amp = 30, sampleRate = sr) +
            generateVowel(300, peakAmp = 9000, sampleRate = sr, fadeInMs = 15, fadeOutMs = 0)
        val postSon = buildPosteriors(
            totalMs = 440,
            pVadFn = { f -> if (f in 14..43) 0.88f else 0.03f },
            rawSegments = listOf(NeuralVadSegment(0.140, 0.440))
        )
        val repSon = SpeechQualityEvaluator.evaluateWithPosteriors(pcmSon, sr, posteriors = postSon)
        assertEquals("收尾截断", repSon.primaryStatus)
        assertEquals(QualitySubReason.OFFSET_SONORANT_CUT, repSon.qualitySubReason)
    }

    @Test
    fun `LRU cache hits on repeated evaluation invalidates on modification or engine mode and bounds at 64 entries`() {
        val sr = 16000
        val cleanPcm = generateRoomTone(140, amp = 30, sampleRate = sr) +
            generateVowel(320, peakAmp = 8800, sampleRate = sr) +
            generateRoomTone(140, amp = 30, sampleRate = sr)

        val wav = File(tempDir, "cached_take.wav")
        writePcmWav(wav, cleanPcm, sr)

        val r1 = SpeechQualityEvaluator.evaluate(wav, engineMode = AcousticEngineMode.CLASSIC)
        val r2 = SpeechQualityEvaluator.evaluate(wav, engineMode = AcousticEngineMode.CLASSIC)
        assertEquals(r1, r2)
        assertEquals(1, SpeechQualityEvaluator.cacheMissesForTest.get())
        assertEquals(1, SpeechQualityEvaluator.cacheHitsForTest.get())

        // Changing engineMode misses cache
        SpeechQualityEvaluator.evaluate(wav, engineMode = AcousticEngineMode.AUTO)
        assertEquals(2, SpeechQualityEvaluator.cacheMissesForTest.get())

        // Changing file length invalidates cache
        val longerPcm = cleanPcm + generateRoomTone(60, amp = 30, sampleRate = sr)
        writePcmWav(wav, longerPcm, sr)
        SpeechQualityEvaluator.evaluate(wav, engineMode = AcousticEngineMode.CLASSIC)
        assertEquals(3, SpeechQualityEvaluator.cacheMissesForTest.get())

        // LRU capacity bound = 64
        SpeechQualityEvaluator.clearCache()
        for (idx in 0 until 70) {
            val f = File(tempDir, "lru_$idx.wav")
            writePcmWav(f, cleanPcm, sr)
            SpeechQualityEvaluator.evaluate(f, engineMode = AcousticEngineMode.CLASSIC)
        }
        assertEquals(64, SpeechQualityEvaluator.cacheSize())
    }

    @Test
    fun `graceful fallback preserves classic DSP clipping and two-tier noise checks when neural unavailable`() {
        val sr = 16000
        // Single-sample pop should NOT trigger clipping, while consecutive saturated pairs SHOULD trigger
        val popPcm = generateRoomTone(140, amp = 30, sampleRate = sr) +
            generateVowel(300, peakAmp = 8000, sampleRate = sr).also { it[500] = 32700 } +
            generateRoomTone(140, amp = 30, sampleRate = sr)
        val popWav = File(tempDir, "single_pop.wav")
        writePcmWav(popWav, popPcm, sr)
        assertEquals("正常", SpeechQualityEvaluator.evaluate(popWav, engineMode = AcousticEngineMode.CLASSIC).primaryStatus)

        val satPcm = generateRoomTone(140, amp = 30, sampleRate = sr) +
            generateVowel(300, peakAmp = 8000, sampleRate = sr).also {
                it[500] = 32650
                it[501] = 32660
                it[900] = -32650
                it[901] = -32660
            } +
            generateRoomTone(140, amp = 30, sampleRate = sr)
        val satWav = File(tempDir, "consec_sat.wav")
        writePcmWav(satWav, satPcm, sr)
        assertEquals("削波/过载", SpeechQualityEvaluator.evaluate(satWav, engineMode = AcousticEngineMode.CLASSIC).primaryStatus)
    }

    @Test
    fun `NaturalAudioCoach fromReport produces zero-jargon differentiated hints and suppresses creaky speaker hint`() {
        val forbiddenJargon = listOf("SNR", "snr", "分贝", "dB", "db", "帧", "VAD", "vad", "清擦音", "后验")

        fun assertZeroJargon(msg: AudioCoachingMessages?) {
            assertNotNull(msg)
            for (term in forbiddenJargon) {
                msg!!.speakerNaturalHint?.let { hint ->
                    assertFalse("Speaker hint leaked jargon '$term': $hint", hint.contains(term))
                }
                msg.controllerTechnicalHint?.let { hint ->
                    assertFalse("Controller hint leaked jargon '$term': $hint", hint.contains(term))
                }
            }
        }

        val dummyBase = SpeechQualityReport(
            primaryStatus = "正常",
            allIssues = emptyList(),
            peakAmplitude = 9000,
            peakDbfs = -11f,
            avgSpeechRms = 2000f,
            speechP85Dbfs = -14f,
            noiseFloorDbfs = -55f,
            snrDb = 41f,
            totalDurationMs = 500,
            activeSpeechDurationMs = 300,
            onsetMarginMs = 100,
            offsetMarginMs = 100,
            clippedSampleCount = 0,
            flatTopRunCount = 0
        )

        // Clean normal -> null
        assertNull(NaturalAudioCoach.fromReport(dummyBase, recordedByPromptSelfControl = true))

        // Transient bump/cough vs ambient steady noise
        val bumpMsg = NaturalAudioCoach.fromReport(
            dummyBase.copy(
                primaryStatus = "底噪偏高",
                qualitySubReason = QualitySubReason.TRANSIENT_BUMP_OR_COUGH,
                transientEventCount = 1
            ),
            recordedByPromptSelfControl = false
        )
        assertZeroJargon(bumpMsg)
        assertTrue(bumpMsg!!.speakerNaturalHint!!.contains("磕碰") || bumpMsg.speakerNaturalHint!!.contains("轻咳"))

        val ambientMsg = NaturalAudioCoach.fromReport(
            dummyBase.copy(
                primaryStatus = "底噪偏高",
                qualitySubReason = QualitySubReason.AMBIENT_STEADY_NOISE
            ),
            recordedByPromptSelfControl = false
        )
        assertZeroJargon(ambientMsg)
        assertTrue(ambientMsg!!.speakerNaturalHint!!.contains("话筒") || ambientMsg.speakerNaturalHint!!.contains("吵"))

        // Fricative onset/offset cuts
        val onsetFricSelf = NaturalAudioCoach.fromReport(
            dummyBase.copy(
                primaryStatus = "开头截断",
                qualitySubReason = QualitySubReason.ONSET_FRICATIVE_CUT
            ),
            recordedByPromptSelfControl = true
        )
        assertZeroJargon(onsetFricSelf)
        assertTrue(onsetFricSelf!!.speakerNaturalHint!!.contains("轻音"))

        val offsetFricRemote = NaturalAudioCoach.fromReport(
            dummyBase.copy(
                primaryStatus = "收尾截断",
                qualitySubReason = QualitySubReason.OFFSET_FRICATIVE_CUT
            ),
            recordedByPromptSelfControl = false
        )
        assertZeroJargon(offsetFricRemote)
        assertTrue(offsetFricRemote!!.speakerNaturalHint!!.contains("轻音"))

        // All other canonical statuses + both control modes
        val allCanonical = listOf("削波/过载", "音量过低", "开头截断", "收尾截断", "起止截断", "极短/空音", "底噪偏高")
        for (st in allCanonical) {
            for (selfCtrl in listOf(true, false)) {
                val m = NaturalAudioCoach.fromReport(
                    dummyBase.copy(primaryStatus = st, qualitySubReason = QualitySubReason.NONE),
                    recordedByPromptSelfControl = selfCtrl
                )
                assertZeroJargon(m)
            }
        }

        // Dialectal creaky voice exemption: speakerNaturalHint MUST be null
        val creaky = NaturalAudioCoach.fromReport(
            dummyBase.copy(primaryStatus = "嘎裂声"),
            recordedByPromptSelfControl = true
        )
        assertNotNull(creaky)
        assertNull(creaky!!.speakerNaturalHint)
        assertZeroJargon(creaky)
    }
}
