package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AcousticAnalyzer
import com.example.audio.AcousticFeatureDiskCache
import com.example.data.AppDatabase
import com.example.data.ProjectRepository
import com.example.viewmodel.RecordingViewModel
import com.example.viewmodel.computeSpeakerPitchSpanFromFiles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SpeakerPitchCalibrationCacheTest {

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

    private fun writeVoicedWav(target: File, f0Hz: Double, sampleRate: Int = 16000, durationMs: Int = 550) {
        val totalSamples = (sampleRate * durationMs) / 1000
        val lead = (sampleRate * 80) / 1000
        val tail = (sampleRate * 80) / 1000
        val activeLen = (totalSamples - lead - tail).coerceAtLeast(1)
        val pcm = ShortArray(totalSamples)
        var phase = 0.0
        for (i in lead until (totalSamples - tail)) {
            val rel = (i - lead).toDouble() / activeLen.toDouble()
            val env = when {
                rel < 0.08 -> rel / 0.08
                rel > 0.92 -> (1.0 - rel) / 0.08
                else -> 1.0
            }
            phase += 2.0 * PI * f0Hz / sampleRate
            val v = (0.6 * sin(phase) + 0.3 * sin(2.0 * phase) + 0.1 * sin(3.0 * phase)) * env * 0.55
            pcm[i] = (v * 32767.0).toInt().toShort()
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
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray())
        bb.putInt(dataBytes)
        for (s in pcm) bb.putShort(s)
        target.writeBytes(bb.array())
    }

    @Test
    fun saveAndClearSpeakerPitchRange_invalidatesAutoPitchOnlyAndPreservesPitchIndependentCaches() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = AppDatabase.getDatabase(app)
        val repo = ProjectRepository(db)
        val vm = RecordingViewModel(app, repo)

        val tempDir = Files.createTempDirectory("phonacq_scoped_cache_test").toFile()
        try {
            val speakerId = 42L
            val wavs = List(5) { idx ->
                File(tempDir, "word_${idx + 1}_speaker_${speakerId}_${1700000500000L + idx * 1000L}.wav").also {
                    writeVoicedWav(it, f0Hz = 180.0 + idx * 18.0)
                }
            }

            // Populate all caches:
            // 1) quickPitchCache + autoPitchCache + AcousticFeatureDiskCache
            val corpusStats = AcousticAnalyzer.resolveSpeakerCorpusStats(tempDir, speakerId, "女", null)
            assertNotNull(corpusStats)
            // 2) envelopeCache
            val env = AcousticAnalyzer.getRealWaveformEnvelope(wavs.first())
            assertTrue(env.isNotEmpty())
            // 3) playbackSpeechBoundsCache
            val bounds = AcousticAnalyzer.detectPlaybackSpeechBoundsMs(wavs.first())
            assertNotNull(bounds)

            assertTrue(AcousticAnalyzer.quickPitchCacheSizeForTest() >= 5)
            assertTrue(AcousticAnalyzer.autoPitchCacheSizeForTest() >= 1)
            assertTrue(AcousticAnalyzer.envelopeCacheSizeForTest() >= 1)
            assertTrue(AcousticAnalyzer.playbackSpeechBoundsCacheSizeForTest() >= 1)
            assertTrue(AcousticFeatureDiskCache.hasLoadedStoreForTest(tempDir))

            val versionBeforeSave = vm.pitchCalibrationVersion.value
            val quickPitchCountBefore = AcousticAnalyzer.quickPitchCacheSizeForTest()
            val envelopeCountBefore = AcousticAnalyzer.envelopeCacheSizeForTest()
            val playbackBoundsCountBefore = AcousticAnalyzer.playbackSpeechBoundsCacheSizeForTest()

            // Act 1: saveSpeakerPitchRange
            val span = computeSpeakerPitchSpanFromFiles(wavs, "女")
            assertNotNull(span)
            assertEquals(
                "Calibration must not invoke analyzeByGender",
                0L,
                AcousticAnalyzer.analyzeByGenderCallCountForTest.get()
            )
            vm.saveSpeakerPitchRange(speakerId, span!!.first, span.second, isAuto = false)

            // Assert: version incremented, autoPitchCache cleared, pitch-independent caches preserved
            assertEquals(versionBeforeSave + 1L, vm.pitchCalibrationVersion.value)
            assertEquals(0, AcousticAnalyzer.autoPitchCacheSizeForTest())
            assertEquals(
                "quickPitchCache must NOT be wiped after saveSpeakerPitchRange",
                quickPitchCountBefore,
                AcousticAnalyzer.quickPitchCacheSizeForTest()
            )
            assertEquals(envelopeCountBefore, AcousticAnalyzer.envelopeCacheSizeForTest())
            assertEquals(playbackBoundsCountBefore, AcousticAnalyzer.playbackSpeechBoundsCacheSizeForTest())
            assertTrue(
                "AcousticFeatureDiskCache memory index must remain loaded after saveSpeakerPitchRange",
                AcousticFeatureDiskCache.hasLoadedStoreForTest(tempDir)
            )
            assertEquals(span, vm.getSpeakerPitchRange(speakerId))

            // Re-populate autoPitchCache and verify clearSpeakerPitchRange also does scoped invalidation
            val statsAfterSave = AcousticAnalyzer.resolveSpeakerCorpusStats(tempDir, speakerId, "女", span)
            assertNotNull(statsAfterSave)
            assertTrue(AcousticAnalyzer.autoPitchCacheSizeForTest() >= 1)

            val versionBeforeClear = vm.pitchCalibrationVersion.value
            vm.clearSpeakerPitchRange(speakerId)

            assertEquals(versionBeforeClear + 1L, vm.pitchCalibrationVersion.value)
            assertEquals(0, AcousticAnalyzer.autoPitchCacheSizeForTest())
            assertEquals(quickPitchCountBefore, AcousticAnalyzer.quickPitchCacheSizeForTest())
            assertEquals(envelopeCountBefore, AcousticAnalyzer.envelopeCacheSizeForTest())
            assertEquals(playbackBoundsCountBefore, AcousticAnalyzer.playbackSpeechBoundsCacheSizeForTest())
            assertTrue(AcousticFeatureDiskCache.hasLoadedStoreForTest(tempDir))
            assertNull(vm.getSpeakerPitchRange(speakerId))
        } finally {
            AcousticFeatureDiskCache.deleteProjectCache(tempDir)
            tempDir.deleteRecursively()
        }
    }
}
