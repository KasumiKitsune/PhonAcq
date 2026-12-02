package com.example.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SmartSplitPriorsTest {

    @Test
    fun acousticEngineModeParsesKeysWithAutoDefault() {
        assertEquals(AcousticEngineMode.AUTO, AcousticEngineMode.fromKey(null))
        assertEquals(AcousticEngineMode.AUTO, AcousticEngineMode.fromKey(""))
        assertEquals(AcousticEngineMode.AUTO, AcousticEngineMode.fromKey("auto"))
        assertEquals(AcousticEngineMode.AUTO, AcousticEngineMode.fromKey("AUTO"))
        assertEquals(AcousticEngineMode.CLASSIC, AcousticEngineMode.fromKey("classic"))
        assertEquals(AcousticEngineMode.CLASSIC, AcousticEngineMode.fromKey("CLASSIC"))
    }

    @Test
    fun hanziSyllablesProduceSyllableGranularityAndFinalLengthening() {
        val plan = SmartSplitPriors.analyze("春眠不觉晓")
        assertEquals("syllable", plan.granularity)
        assertEquals(listOf("春", "眠", "不", "觉", "晓"), plan.units)
        assertEquals(5, plan.durationWeights.size)
        assertEquals(5, plan.acousticClasses.size)
        assertTrue(plan.acousticClasses.all { it == "syllable" })
        // Final syllable should carry lengthening multiplier (> first syllable)
        assertTrue(plan.durationWeights.last() > plan.durationWeights.first())

        // Light clitic carries lower duration weight
        val cliticPlan = SmartSplitPriors.analyze("好的")
        assertEquals(listOf("好", "的"), cliticPlan.units)
        assertTrue(cliticPlan.durationWeights[1] < cliticPlan.durationWeights[0])

        // Numeric tone suffix stays attached to Hanzi
        val tonedHanzi = SmartSplitPriors.analyze("妈55麻35")
        assertEquals(listOf("妈55", "麻35"), tonedHanzi.units)
    }

    @Test
    fun continuousPinyinSegmentsAccurately() {
        val py1 = SmartSplitPriors.analyze("chunmian")
        assertEquals("syllable", py1.granularity)
        assertEquals(listOf("chun", "mian"), py1.units)

        val py2 = SmartSplitPriors.analyze("zhōngguó")
        assertEquals(listOf("zhōng", "guó"), py2.units)

        val py3 = SmartSplitPriors.analyze("xi'an")
        assertEquals(listOf("xi", "an"), py3.units)

        val py4 = SmartSplitPriors.analyze("fangan")
        assertEquals(listOf("fan", "gan"), py4.units)
    }

    @Test
    fun ipaAffricatesModifiersAndOnsetRimeVsPhoneDecomposition() {
        // Implicit affricates tʂ, tɕ + aspiration modifier ʰ stay atomic
        val phones1 = SmartSplitPriors.tokenizeIpaPhones("tɕʰyən˥")
        assertEquals(listOf("tɕʰ", "y", "ə", "n˥"), phones1)

        val phones2 = SmartSplitPriors.tokenizeIpaPhones("tʂaː")
        assertEquals(listOf("tʂ", "aː"), phones2)

        // With preferredGranularity = "onset-rime", toned monosyllable splits into onset + rime
        val onsetRime = SmartSplitPriors.analyze("tɕʰyən˥", preferredGranularity = "onset-rime")
        assertEquals("phone", onsetRime.granularity)
        assertEquals(listOf("tɕʰ", "yən˥"), onsetRime.units)
        assertEquals(listOf("voiceless-obs", "vowel"), onsetRime.acousticClasses)

        // With preferredGranularity = "phone", splits into atomic phones with accurate acoustic classes
        val phonePlan = SmartSplitPriors.analyze("tɕʰyən˥", preferredGranularity = "phone")
        assertEquals("phone", phonePlan.granularity)
        assertEquals(listOf("tɕʰ", "y", "ə", "n˥"), phonePlan.units)
        assertEquals(
            listOf("voiceless-obs", "vowel", "vowel", "nasal-liquid"),
            phonePlan.acousticClasses
        )
        assertEquals(phonePlan.units.size, phonePlan.durationWeights.size)

        // Tone-anchored polysyllabic IPA splits into syllables by default and phones when requested
        val polySyl = SmartSplitPriors.analyze("tɕʰyən˥miɛn˧˥", preferredGranularity = "syllable")
        assertEquals("syllable", polySyl.granularity)
        assertEquals(listOf("tɕʰyən˥", "miɛn˧˥"), polySyl.units)

        val polyPhone = SmartSplitPriors.analyze("tɕʰyən˥miɛn˧˥", preferredGranularity = "phone")
        assertEquals("phone", polyPhone.granularity)
        assertTrue(polyPhone.units.size >= 7)
        assertEquals("tɕʰ", polyPhone.units.first())
    }

    @Test
    fun expectedCountGuaranteesStrictLengthAlignment() {
        // Exact match picks onset-rime (2) vs phone (4)
        val exact2 = SmartSplitPriors.analyze("tɕʰyən˥", expectedCount = 2)
        assertEquals(2, exact2.units.size)
        assertEquals(2, exact2.durationWeights.size)
        assertEquals(2, exact2.acousticClasses.size)

        val exact4 = SmartSplitPriors.analyze("tɕʰyən˥", expectedCount = 4)
        assertEquals(4, exact4.units.size)
        assertEquals(4, exact4.durationWeights.size)
        assertEquals(4, exact4.acousticClasses.size)

        // Downsampling (5 Hanzi -> expected 3)
        val merged = SmartSplitPriors.analyze("春眠不觉晓", expectedCount = 3)
        assertEquals(3, merged.units.size)
        assertEquals(3, merged.durationWeights.size)
        assertEquals(3, merged.acousticClasses.size)
        assertTrue(merged.durationWeights.all { it.isFinite() && it > 0.0 })

        // Upsampling (2 Hanzi -> expected 5)
        val expanded = SmartSplitPriors.analyze("你好", expectedCount = 5)
        assertEquals(5, expanded.units.size)
        assertEquals(5, expanded.durationWeights.size)
        assertEquals(5, expanded.acousticClasses.size)
        assertTrue(expanded.durationWeights.all { it.isFinite() && it > 0.0 })

        // Blank text with expectedCount still aligns strictly
        val blank = SmartSplitPriors.analyze("   ", expectedCount = 4, preferredGranularity = "syllable")
        assertEquals(4, blank.units.size)
        assertEquals(4, blank.durationWeights.size)
        assertEquals(4, blank.acousticClasses.size)
    }

    @Test
    fun jsonCodecRoundTripsNativePayloads() {
        val vadJson = """{"ok":true,"segments":[{"startSec":0.12,"endSec":0.85}],"durationSec":1.2,"usedNeural":true,"modelTag":"TGrid-VAD-1.0"}"""
        val vad = AcousticAlignJsonCodec.decodeVadResult(vadJson)!!
        assertEquals(1, vad.segments.size)
        assertEquals(0.12, vad.segments[0].startSec, 1e-6)
        assertEquals(0.85, vad.segments[0].endSec, 1e-6)
        assertEquals(1.2, vad.durationSec, 1e-6)
        assertTrue(vad.usedNeural)
        assertEquals("TGrid-VAD-1.0", vad.modelTag)

        val alignJson = """{"ok":true,"boundariesSec":[0.52],"unitBoundsSec":[[0.1,0.52],[0.52,0.9]],"confidence":0.87,"usedNeural":true,"fallbackReason":null}"""
        val align = AcousticAlignJsonCodec.decodeAlignResult(alignJson)!!
        assertEquals(listOf(0.52), align.boundariesSec)
        assertEquals(listOf(0.1 to 0.52, 0.52 to 0.9), align.unitBoundsSec)
        assertEquals(0.87, align.confidence, 1e-6)
        assertTrue(align.usedNeural)
        assertNull(align.fallbackReason)

        val snapJson = """{"ok":true,"snappedTimeSec":0.535,"originalTimeSec":0.52,"deltaMs":15.0,"confidence":0.81,"snapped":true}"""
        val snap = AcousticAlignJsonCodec.decodeSnapResult(snapJson)!!
        assertEquals(0.535, snap.snappedTimeSec, 1e-6)
        assertEquals(0.52, snap.originalTimeSec, 1e-6)
        assertEquals(15.0, snap.deltaMs, 1e-6)
        assertTrue(snap.snapped)

        assertNull(AcousticAlignJsonCodec.decodeVadResult("""{"ok":false,"error":"bad"}"""))
    }

    @Test
    fun androidBridgeGracefullyDegradesWhenNativeLibAbsent() {
        // In Android host JUnit tests, libtg_jni.so is not loaded; all bridge calls must safely return null/false.
        assertFalse(AcousticAlignPlatformBridge.isAvailable())
        assertNull(AcousticAlignPlatformBridge.getModelsInfoJson())
        assertNull(AcousticAlignPlatformBridge.detectSpeechVadV2(FloatArray(1600), 16000))
        assertNull(AcousticAlignPlatformBridge.detectSpeechVadV2(File("nonexistent.wav")))
        assertNull(AcousticAlignPlatformBridge.alignSplitSegV2(FloatArray(1600), 16000, 0.0, 0.1, 2))
        assertNull(AcousticAlignPlatformBridge.alignSplitSegV2(File("nonexistent.wav"), 0.0, 0.1, 2))
        assertNull(AcousticAlignPlatformBridge.snapBoundarySegV2(FloatArray(1600), 16000, 0.05, 0.0, 0.1))
    }
}
