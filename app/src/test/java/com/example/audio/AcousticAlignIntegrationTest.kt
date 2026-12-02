package com.example.audio

import com.example.data.Word
import com.example.i18n.TextGridVisualStrings
import com.example.textgrid.codec.TextGridCodec
import com.example.utils.PraatCollectionExporter
import com.example.utils.TextGridFormatConfig
import com.example.utils.TextGridPreset
import com.example.utils.ZipUtility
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
import kotlin.math.sin
import kotlin.random.Random

class AcousticAlignIntegrationTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("phonacq_acoustic_align_it").toFile()
        AcousticAnalyzer.defaultEngineMode = AcousticEngineMode.AUTO
        AcousticAnalyzer.clearCache()
    }

    @After
    fun tearDown() {
        AcousticAnalyzer.defaultEngineMode = AcousticEngineMode.AUTO
        AcousticAnalyzer.clearCache()
        tempDir.deleteRecursively()
    }

    private fun writePcmWav(file: File, samples: ShortArray, sampleRate: Int = 16000) {
        val dataBytes = samples.size * 2
        val bb = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + dataBytes)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1) // PCM
        bb.putShort(1) // mono
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataBytes)
        for (s in samples) {
            bb.putShort(s)
        }
        file.writeBytes(bb.array())
    }

    private fun generateRoomTone(ms: Int, sampleRate: Int = 16000, amp: Int = 30, seed: Int = 7): ShortArray {
        val rng = Random(seed)
        val n = (sampleRate * ms) / 1000
        return ShortArray(n) { ((rng.nextDouble() * 2.0 - 1.0) * amp).toInt().toShort() }
    }

    private fun generateVowel(ms: Int, f0Hz: Double, peakAmp: Int = 9500, sampleRate: Int = 16000): ShortArray {
        val n = (sampleRate * ms) / 1000
        val fade = ((sampleRate * 15) / 1000).coerceAtMost((n / 4).coerceAtLeast(1))
        return ShortArray(n) { i ->
            val t = i.toDouble() / sampleRate
            val wave = 0.65 * sin(2.0 * PI * f0Hz * t) +
                0.25 * sin(2.0 * PI * (2.0 * f0Hz) * t) +
                0.10 * sin(2.0 * PI * (3.0 * f0Hz) * t)
            val env = when {
                i < fade -> i.toDouble() / fade
                i > n - fade -> (n - i).toDouble() / fade
                else -> 1.0
            }
            (wave * peakAmp * env).toInt().coerceIn(-32767, 32767).toShort()
        }
    }

    private fun buildDisyllableWav(name: String = "disyllable.wav"): File {
        val samples = generateRoomTone(140, seed = 1) +
            generateVowel(260, f0Hz = 185.0) +
            generateRoomTone(80, amp = 25, seed = 2) +
            generateVowel(270, f0Hz = 165.0) +
            generateRoomTone(150, seed = 3)
        val wav = File(tempDir, name)
        writePcmWav(wav, samples)
        return wav
    }

    @Test
    fun textGridFormatConfigPersistsAndRestoresAcousticEngineMode() {
        val defaultCfg = TextGridFormatConfig()
        assertEquals(AcousticEngineMode.AUTO, defaultCfg.acousticEngineMode)

        val classicCfg = defaultCfg.copy(
            preset = TextGridPreset.MFA_WORDS_PHONES,
            acousticEngineMode = AcousticEngineMode.CLASSIC
        )
        val roundTripped = TextGridFormatConfig.fromJsonString(classicCfg.toJsonString())
        assertEquals(AcousticEngineMode.CLASSIC, roundTripped.acousticEngineMode)
        assertEquals(TextGridPreset.MFA_WORDS_PHONES, roundTripped.preset)

        // Legacy JSON without acousticEngineMode must default cleanly to AUTO
        val legacyJson = """{"preset":"CHINESE_DIALECT","shortTextFormat":false,"timeDecimals":6}"""
        val migrated = TextGridFormatConfig.fromJsonString(legacyJson)
        assertEquals(TextGridPreset.CHINESE_DIALECT, migrated.preset)
        assertEquals(AcousticEngineMode.AUTO, migrated.acousticEngineMode)
    }

    @Test
    fun offlineVadAndAnalyzerDegradeGracefullyAcrossAutoAndClassicModes() {
        val wav = buildDisyllableWav("graceful_vad.wav")

        val autoBounds = AcousticAnalyzer.detectPlaybackSpeechBoundsMs(wav, AcousticEngineMode.AUTO)
        val classicBounds = AcousticAnalyzer.detectPlaybackSpeechBoundsMs(wav, AcousticEngineMode.CLASSIC)
        assertNotNull(autoBounds)
        assertNotNull(classicBounds)
        assertTrue(autoBounds!!.second > autoBounds.first)
        assertTrue(classicBounds!!.second > classicBounds.first)

        val autoAnalysis = AcousticAnalyzer.analyzeByGender(
            file = wav,
            speakerGender = "女",
            segmentCount = 2,
            segmentLabels = listOf("中", "国"),
            engineMode = AcousticEngineMode.AUTO
        )
        val classicAnalysis = AcousticAnalyzer.analyzeByGender(
            file = wav,
            speakerGender = "女",
            segmentCount = 2,
            segmentLabels = listOf("中", "国"),
            engineMode = AcousticEngineMode.CLASSIC
        )
        assertNotNull(autoAnalysis)
        assertNotNull(classicAnalysis)
        assertEquals(2, autoAnalysis!!.segments.size)
        assertEquals(2, classicAnalysis!!.segments.size)
        assertTrue(autoAnalysis.segments[0].endSec > autoAnalysis.segments[0].startSec)
        assertTrue(autoAnalysis.segments[1].endSec > autoAnalysis.segments[1].startSec)

        val autoQuality = SpeechQualityEvaluator.evaluate(wav, engineMode = AcousticEngineMode.AUTO)
        val classicQuality = SpeechQualityEvaluator.evaluate(wav, engineMode = AcousticEngineMode.CLASSIC)
        assertEquals("正常", autoQuality.primaryStatus)
        assertEquals("正常", classicQuality.primaryStatus)
        assertTrue(autoQuality.onsetMarginMs >= 60)
        assertTrue(autoQuality.offsetMarginMs >= 60)
    }

    @Test
    fun mfaAndChineseDialectTextGridGenerationWithPhoneIntervalsPreservesContinuity() {
        val wav = buildDisyllableWav("mfa_dialect.wav")
        val durSec = AcousticAnalyzer.getExactWavDurationSec(wav)
        val word = Word(
            id = 42L,
            projectId = 1L,
            text = "中国",
            remark = "[tʂʊŋ55 kuo35] | China",
            speakerNote = "",
            groupName = "双音节词",
            originalIndex = 0,
            isRecorded = true,
            durationMs = (durSec * 1000.0).toLong()
        )
        val analysis = AcousticAnalyzer.analyzeByGender(
            file = wav,
            speakerGender = "女",
            segmentCount = 2,
            segmentLabels = listOf("中", "国"),
            engineMode = AcousticEngineMode.AUTO
        )
        assertNotNull(analysis)

        // 1. MFA preset (words + phones) under AUTO & CLASSIC modes
        val mfaAuto = TextGridFormatConfig.fromPreset(TextGridPreset.MFA_WORDS_PHONES)
            .copy(acousticEngineMode = AcousticEngineMode.AUTO)
        val mfaClassic = mfaAuto.copy(acousticEngineMode = AcousticEngineMode.CLASSIC)

        val tgAuto = ZipUtility.buildPraatTextGrid(word, analysis, durSec, config = mfaAuto, wavFile = wav)
        val tgClassic = ZipUtility.buildPraatTextGrid(word, analysis, durSec, config = mfaClassic, wavFile = wav)

        val parsedAuto = TextGridCodec.parseText(tgAuto, defaultName = word.text)
        val parsedClassic = TextGridCodec.parseText(tgClassic, defaultName = word.text)
        assertNotNull(parsedAuto.document)
        assertNotNull(parsedClassic.document)
        assertEquals(2, parsedAuto.document!!.tiers.size)
        assertEquals("words", parsedAuto.document!!.tiers[0].name)
        assertEquals("phones", parsedAuto.document!!.tiers[1].name)

        // 2. Chinese Dialect 4-tier preset (words + syllables + ipa + tones)
        val dialectCfg = TextGridFormatConfig.fromPreset(TextGridPreset.CHINESE_DIALECT)
            .copy(acousticEngineMode = AcousticEngineMode.AUTO)
        val dialectTg = ZipUtility.buildPraatTextGrid(word, analysis, durSec, config = dialectCfg, wavFile = wav)
        val parsedDialect = TextGridCodec.parseText(dialectTg, defaultName = word.text)
        assertNotNull(parsedDialect.document)
        assertEquals(4, parsedDialect.document!!.tiers.size)
        assertEquals(listOf("words", "syllables", "ipa", "tones"), parsedDialect.document!!.tiers.map { it.name })

        // 3. Verify phone-level sub-syllable intervals render strictly continuous phones tier
        val explicitPhones = listOf(
            Triple(0.140, 0.215, "tʂ"),
            Triple(0.215, 0.320, "ʊ"),
            Triple(0.320, 0.400, "ŋ55"),
            Triple(0.480, 0.540, "k"),
            Triple(0.540, 0.640, "u"),
            Triple(0.640, 0.750, "o35")
        )
        val builtTiers = TextGridFormatConfig.buildConfiguredTiers(
            config = mfaAuto,
            word = word,
            analysis = analysis,
            domainXmax = durSec,
            speechStartRaw = 0.140,
            speechEndRaw = 0.750,
            rawCharIntervals = listOf(Triple(0.140, 0.400, "中"), Triple(0.400, 0.750, "国")),
            quantizeDecimals = 6,
            rawPhoneIntervals = explicitPhones
        )
        val phonesTier = builtTiers.first { it.name == "phones" }
        val nonEmptyLabels = phonesTier.intervals.map { it.third }.filter { it.isNotEmpty() }
        assertEquals(listOf("tʂ", "ʊ", "ŋ55", "k", "u", "o35"), nonEmptyLabels)
        for (i in 0 until phonesTier.intervals.lastIndex) {
            assertEquals(phonesTier.intervals[i].second, phonesTier.intervals[i + 1].first, 1e-6)
        }
    }

    @Test
    fun smartSplitPriorsSupportsSyllableAndPhoneGranularities() {
        val sylPlan = SmartSplitPriors.analyze(
            text = "中 国",
            expectedCount = 2,
            preferredGranularity = "syllable"
        )
        assertEquals(2, sylPlan.units.size)
        assertEquals(2, sylPlan.durationWeights.size)
        assertEquals(2, sylPlan.acousticClasses.size)

        val phonePlan = SmartSplitPriors.analyze(
            text = "tʂʊŋ55",
            expectedCount = null,
            preferredGranularity = "phone"
        )
        assertTrue("Expected multi-phone IPA decomposition, got ${phonePlan.units}", phonePlan.units.size >= 2)
        assertEquals(phonePlan.units.size, phonePlan.durationWeights.size)
        assertEquals(phonePlan.units.size, phonePlan.acousticClasses.size)
    }

    @Test
    fun userFacingSettingsCopyContainsZeroTechnicalJargon() {
        val forbiddenTokens = listOf(
            "TGrid", "VADNetV2", "AcouSeg", "SegNet", "ConvNeXt",
            "BiGRU", "JNI", "Rust", ".tgnn", "DSP"
        )
        val allUiStrings = listOf(
            TextGridVisualStrings.zhCN.prefAutoSplitMode,
            TextGridVisualStrings.zhCN.optAutoSplitSmart,
            TextGridVisualStrings.zhCN.optAutoSplitClassic,
            TextGridVisualStrings.zhCN.prefAutoSplitSmartHint,
            TextGridVisualStrings.zhCN.prefAutoSplitClassicHint,
            TextGridVisualStrings.enUS.prefAutoSplitMode,
            TextGridVisualStrings.enUS.optAutoSplitSmart,
            TextGridVisualStrings.enUS.optAutoSplitClassic,
            TextGridVisualStrings.enUS.prefAutoSplitSmartHint,
            TextGridVisualStrings.enUS.prefAutoSplitClassicHint
        )

        assertEquals("自动切分方式", TextGridVisualStrings.zhCN.prefAutoSplitMode)
        assertEquals("智能声学（推荐）", TextGridVisualStrings.zhCN.optAutoSplitSmart)
        assertEquals("经典能量", TextGridVisualStrings.zhCN.optAutoSplitClassic)
        assertEquals("Smart Acoustic (Recommended)", TextGridVisualStrings.enUS.optAutoSplitSmart)
        assertEquals("Classic Energy", TextGridVisualStrings.enUS.optAutoSplitClassic)

        for (text in allUiStrings) {
            for (forbidden in forbiddenTokens) {
                assertFalse(
                    "Forbidden technical jargon '$forbidden' found in UI string: '$text'",
                    text.contains(forbidden, ignoreCase = true)
                )
            }
        }
    }

    @Test
    fun praatCollectionBuildTextGridObjectPassesWavFileAndOutputsPhonesAndIpaTiers() {
        val wav = buildDisyllableWav("collection_tg.wav")
        val durSec = AcousticAnalyzer.getExactWavDurationSec(wav)
        val word = Word(
            id = 88L,
            projectId = 1L,
            text = "中国",
            remark = "[tʂʊŋ55 kuo35] | China",
            speakerNote = "",
            groupName = "双音节词",
            originalIndex = 0,
            isRecorded = true,
            durationMs = (durSec * 1000.0).toLong()
        )
        val analysis = AcousticAnalyzer.analyzeByGender(
            file = wav,
            speakerGender = "女",
            segmentCount = 2,
            segmentLabels = listOf("中", "国"),
            engineMode = AcousticEngineMode.AUTO
        )
        assertNotNull(analysis)

        val mfaConfig = TextGridFormatConfig.fromPreset(TextGridPreset.MFA_WORDS_PHONES)
            .copy(acousticEngineMode = AcousticEngineMode.AUTO)
        val mfaObj = PraatCollectionExporter.buildPraatTextGridObject(
            objectName = "SPK01_001_中国",
            word = word,
            analysis = analysis,
            exactDomainXmax = durSec,
            textGridConfig = mfaConfig,
            wavFile = wav
        )
        assertEquals(listOf("words", "phones"), mfaObj.tiers.map { it.name })
        val mfaPhonesTier = mfaObj.tiers[1] as PraatCollectionExporter.PraatIntervalTier
        assertTrue(mfaPhonesTier.intervals.any { it.text.isNotBlank() })
        assertEquals(0.0, mfaPhonesTier.intervals.first().xmin, 1e-6)
        assertEquals(durSec, mfaPhonesTier.intervals.last().xmax, 1e-6)
        for (i in 0 until mfaPhonesTier.intervals.lastIndex) {
            assertEquals(mfaPhonesTier.intervals[i].xmax, mfaPhonesTier.intervals[i + 1].xmin, 1e-6)
        }

        val dialectConfig = TextGridFormatConfig.fromPreset(TextGridPreset.CHINESE_DIALECT)
            .copy(acousticEngineMode = AcousticEngineMode.AUTO)
        val dialectObj = PraatCollectionExporter.buildPraatTextGridObject(
            objectName = "SPK01_001_中国",
            word = word,
            analysis = analysis,
            exactDomainXmax = durSec,
            textGridConfig = dialectConfig,
            wavFile = wav
        )
        assertEquals(listOf("words", "syllables", "ipa", "tones"), dialectObj.tiers.map { it.name })
        val ipaTier = dialectObj.tiers[2] as PraatCollectionExporter.PraatIntervalTier
        assertTrue(ipaTier.intervals.any { it.text.isNotBlank() })
        assertEquals(0.0, ipaTier.intervals.first().xmin, 1e-6)
        assertEquals(durSec, ipaTier.intervals.last().xmax, 1e-6)
        for (i in 0 until ipaTier.intervals.lastIndex) {
            assertEquals(ipaTier.intervals[i].xmax, ipaTier.intervals[i + 1].xmin, 1e-6)
        }
    }
}
