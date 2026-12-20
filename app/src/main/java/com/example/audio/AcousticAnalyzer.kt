package com.example.audio

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
import com.example.data.Word
import com.example.i18n.S
import com.example.i18n.withArgs
import java.io.File
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.*

object AcousticAnalyzer {
    private const val TAG = "AcousticAnalyzer"
    private const val MAX_NEURAL_ALIGN_SPAN_SEC = 25.0
    private const val MAX_NEURAL_F0_SPAN_SEC = 15.0

    internal const val PITCH_SRC_UV: Byte = 0
    internal const val PITCH_SRC_DSP: Byte = 1
    internal const val PITCH_SRC_DSP_NN: Byte = 2
    internal const val PITCH_SRC_NN: Byte = 3

    @Volatile
    var defaultEngineMode: AcousticEngineMode = AcousticEngineMode.AUTO

    /**
     * Optional JVM unit-test hooks for deterministic verification of SwiftF0 gating/fusion
     * without requiring native libraries in Android local unit test JVMs. Production builds leave null.
     */
    @Volatile
    internal var testSmartEngineOverride: Boolean? = null

    @Volatile
    internal var testSwiftF0Provider: ((samples: FloatArray, sampleRate: Int, startOffsetSec: Double) -> NeuralPitchTrack?)? = null

    internal fun isSmartEngineActive(engineMode: AcousticEngineMode = defaultEngineMode): Boolean {
        if (engineMode != AcousticEngineMode.AUTO) return false
        testSmartEngineOverride?.let { return it }
        return runCatching {
            AcousticAlignPlatformBridge.isAvailable()
        }.getOrDefault(false)
    }

    internal fun isSwiftF0Active(engineMode: AcousticEngineMode = defaultEngineMode): Boolean {
        if (engineMode != AcousticEngineMode.AUTO) return false
        if (testSwiftF0Provider != null) return true
        return runCatching {
            AcousticAlignPlatformBridge.hasSwiftF0()
        }.getOrDefault(false)
    }

    private fun effectiveEngineTag(engineMode: AcousticEngineMode): String {
        val smart = isSmartEngineActive(engineMode) ||
            isSwiftF0Active(engineMode) ||
            (engineMode == AcousticEngineMode.AUTO && AuxiliaryDenoiser.isAvailable())
        return if (smart) "smart" else "classic"
    }

    private fun <K, V> createBoundedLruMap(maxEntries: Int): MutableMap<K, V> {
        return Collections.synchronizedMap(
            object : LinkedHashMap<K, V>(maxEntries + 16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean {
                    return size > maxEntries
                }
            }
        )
    }

    @Immutable
    data class SegmentInterval(
        val startSec: Double,
        val endSec: Double,
        val label: String
    )

    @Immutable
    data class AnalysisResult(
        val isValidVoiced: Boolean,
        val intensityDbfs: Float,
        val peakDbfs: Float,
        val snrDb: Float,
        val jitterPercent: Float,
        val shimmerPercent: Float,
        val pitchMean: Float,
        val pitchMin: Float,
        val pitchMax: Float,
        val pitchRange: String,
        val isPitchCalibrated: Boolean,
        val chaoToneNumbers: String,
        val toneCode: String,
        val toneDesc: String,
        val toneTrajectory: String,
        val contourPoints: List<Float>, // Normalized 0f..1f (mapping to Chao 1..5 in log scale)
        val rawVoicedPitches: List<Float>,
        val speakerF1: List<Int>,
        val speakerF2: List<Int>,
        val segmentCount: Int,
        val segments: List<SegmentInterval>,
        val creakyBreaks: Int,
        val voicedDurationMs: Int,
        val totalDurationMs: Int,
        val syllableToneNumbers: List<String> = emptyList(),
        val speakerF3: List<Int> = emptyList(),
        val formantTrajectories: List<SyllableFormantTrajectory> = emptyList(),
        val isCheckedTone: Boolean = false,
        val checkedToneRatio: Float = 1.0f,
        val syllableCheckedFlags: List<Boolean> = emptyList(),
        val syllableNeutralFlags: List<Boolean> = emptyList(),
        val syllableVoicedMs: List<Int> = emptyList(),
        val usedAuxDenoiseForF0: Boolean = false
    )

    @Immutable
    data class PhoneticAcousticResult(
        val isValidVoiced: Boolean,
        val pitchMean: Float,
        val pitchMin: Float,
        val pitchMax: Float,
        val pitchRange: String,
        val isPitchCalibrated: Boolean,
        val chaoToneNumbers: String,
        val toneCode: String,
        val toneDesc: String,
        val toneTrajectory: String,
        val speakerF1: List<Int>,
        val speakerF2: List<Int>,
        val segmentCount: Int,
        val segments: List<SegmentInterval>,
        val intensityDbfs: Float,
        val peakDbfs: Float,
        val filePath: String,
        val fileSizeKb: Double,
        val contourPoints: List<Float>,
        val snrDb: Float,
        val jitterPercent: Float,
        val shimmerPercent: Float,
        val syllableToneNumbers: List<String> = emptyList(),
        val speakerF3: List<Int> = emptyList(),
        val formantTrajectories: List<SyllableFormantTrajectory> = emptyList(),
        val voicedDurationMs: Int = 0,
        val isCheckedTone: Boolean = false,
        val checkedToneRatio: Float = 1.0f,
        val canonicalToneNumbers: String = "",
        val canonicalToneName: String = "",
        val isToneOutlier: Boolean = false,
        val syllableCheckedFlags: List<Boolean> = emptyList(),
        val syllableNeutralFlags: List<Boolean> = emptyList(),
        val syllableVoicedMs: List<Int> = emptyList(),
        val usedAuxDenoiseForF0: Boolean = false
    )

    private data class CacheKey(
        val path: String,
        val lastModified: Long,
        val fileLength: Long,
        val genderKey: String,
        val segmentCount: Int,
        val pitchMin: Int,
        val pitchMax: Int,
        val medianDurMs: Int = -1
    )

    internal data class QuickPitchSummary(
        val isValidVoiced: Boolean,
        val perSyllableVoicedMs: Int,
        val interiorCorePitches: FloatArray
    )

    @Immutable
    data class SpeakerCorpusAcousticStats(
        val fileCount: Int,
        val latestModified: Long,
        val pitchRange: Pair<Float, Float>,
        val medianVoicedDurationMs: Int
    )

    private val analysisCache = createBoundedLruMap<CacheKey, AnalysisResult>(4000)
    private val envelopeCache = createBoundedLruMap<String, List<Float>>(3000)
    private val playbackSpeechBoundsCache = createBoundedLruMap<String, Pair<Int, Int>>(3000)
    private val quickPitchCache = createBoundedLruMap<String, QuickPitchSummary>(4000)
    private val autoPitchCache = createBoundedLruMap<String, SpeakerCorpusAcousticStats>(256)
    private val corpusStatsLocks = ConcurrentHashMap<String, Any>()

    internal val analyzeByGenderCallCountForTest = java.util.concurrent.atomic.AtomicLong(0L)

    internal fun resetTestStats() {
        analyzeByGenderCallCountForTest.set(0L)
    }

    internal fun analysisCacheSizeForTest(): Int = analysisCache.size
    internal fun envelopeCacheSizeForTest(): Int = envelopeCache.size
    internal fun playbackSpeechBoundsCacheSizeForTest(): Int = playbackSpeechBoundsCache.size
    internal fun quickPitchCacheSizeForTest(): Int = quickPitchCache.size
    internal fun autoPitchCacheSizeForTest(): Int = autoPitchCache.size

    private val dspWorkerCount: Int by lazy {
        Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
    }

    private val dspExecutor: java.util.concurrent.ExecutorService by lazy {
        java.util.concurrent.Executors.newFixedThreadPool(dspWorkerCount) { runnable ->
            Thread(runnable, "PhonAcq-DSP-Worker").apply { isDaemon = true }
        }
    }

    internal fun isAnalysisCached(
        file: File,
        speakerGender: String?,
        segmentCount: Int = 1,
        pitchRange: Pair<Float, Float>? = null,
        segmentLabels: List<String> = emptyList(),
        speakerMedianVoicedMs: Int = -1,
        engineMode: AcousticEngineMode = defaultEngineMode
    ): Boolean {
        if (!file.exists() || file.length() <= 44L) return false
        val normGender = speakerGender?.trim() ?: ""
        val labelSig = segmentLabels.joinToString("|")
        val engineTag = effectiveEngineTag(engineMode)
        val pMin = pitchRange?.first?.toInt() ?: -1
        val pMax = pitchRange?.second?.toInt() ?: -1
        val key = CacheKey(
            path = "v6|$engineTag|$normGender|$labelSig|${file.absolutePath}",
            lastModified = file.lastModified(),
            fileLength = file.length(),
            genderKey = normGender,
            segmentCount = segmentCount,
            pitchMin = pMin,
            pitchMax = pMax,
            medianDurMs = speakerMedianVoicedMs
        )
        if (analysisCache.containsKey(key)) return true
        val diskKey = AcousticFeatureDiskCache.buildAnalysisKey(
            file = file,
            normGender = normGender,
            segmentCount = segmentCount,
            pitchMin = pMin,
            pitchMax = pMax,
            medianDurMs = speakerMedianVoicedMs,
            labelSig = "eng=$engineTag|$labelSig"
        )
        return AcousticFeatureDiskCache.getAnalysis(file, diskKey) != null
    }

    data class WavHeaderFormat(
        val sampleRate: Int = 44100,
        val channels: Int = 1,
        val bitsPerSample: Int = 16,
        val dataOffset: Int = 44,
        val dataSize: Long = -1L,
        val audioFormat: Int = WavPcmDecoder.FORMAT_PCM
    ) {
        val bytesPerSample: Int get() = (bitsPerSample / 8).coerceAtLeast(1)
        val blockAlign: Int get() = (channels * bytesPerSample).coerceAtLeast(1)
        val avgBytesPerSec: Int get() = (sampleRate * blockAlign).coerceAtLeast(1)
    }

    fun readWavHeaderFormat(file: File?): WavHeaderFormat {
        val info = WavPcmDecoder.readHeader(file) ?: return WavHeaderFormat()
        return WavHeaderFormat(
            sampleRate = info.sampleRate.coerceIn(8000, 192000),
            channels = info.channels.coerceIn(1, 64),
            bitsPerSample = info.bitsPerSample,
            dataOffset = info.dataOffset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            dataSize = info.dataSize,
            audioFormat = info.audioFormat
        )
    }

    /**
     * Returns exact sample-accurate duration in seconds of a WAV file by inspecting its RIFF chunks.
     * Immune to trailing `LIST`/`INFO`/`bext`/`cue ` chunks and non-standard chunk ordering.
     */
    fun getExactWavDurationSec(file: File?): Double {
        if (file == null || !file.exists() || file.length() <= 44L) return 0.1
        val info = WavPcmDecoder.readHeader(file)
        if (info != null && info.durationSec.isFinite() && info.durationSec > 0.0) {
            return info.durationSec.coerceAtLeast(0.05)
        }
        val pcmBytes = (file.length() - 44L).coerceAtLeast(0L)
        return (pcmBytes.toDouble() / (44100.0 * 2.0)).coerceAtLeast(0.05)
    }

    /**
     * Extracts genuine amplitude envelope points from a recorded WAV file.
     * Returns emptyList() if the file does not exist or has no audio data.
     */
    fun getRealWaveformEnvelope(file: File?, bins: Int = 28): List<Float> {
        if (file == null || !file.exists() || file.length() <= 44L) return emptyList()
        val cacheKey = "${file.absolutePath}_${file.lastModified()}_${file.length()}_$bins"
        envelopeCache[cacheKey]?.let { return it }

        val pcm = loadWavPcm(file) ?: return emptyList()
        if (pcm.isEmpty()) return emptyList()

        val chunkSize = (pcm.size / bins).coerceAtLeast(1)
        val rawRms = FloatArray(bins)
        var maxRms = 0.001f

        for (b in 0 until bins) {
            val start = b * chunkSize
            val end = if (b == bins - 1) pcm.size else ((b + 1) * chunkSize).coerceAtMost(pcm.size)
            if (start >= end) continue
            var sumSq = 0.0
            for (i in start until end) {
                val s = pcm[i].toDouble()
                sumSq += s * s
            }
            val rms = sqrt(sumSq / (end - start)).toFloat()
            rawRms[b] = rms
            if (rms > maxRms) maxRms = rms
        }

        // Normalize relative to peak RMS while preserving dynamic range
        val scaleRef = maxRms.coerceAtLeast(0.02f)
        val result = rawRms.map { (it / scaleRef).coerceIn(0.04f, 1.0f) }
        envelopeCache[cacheKey] = result
        return result
    }

    /**
     * Non-destructively detects active speech boundaries [startMs, endMs] for skip-silence audition.
     * The WAV file on disk is NEVER modified so acoustic details and leading/trailing silence margins remain intact.
     * Returns null when the file is unavailable, very short, or nearly silent.
     */
    private fun safeRoundToInt(value: Double, fallback: Int = 0): Int =
        if (value.isFinite()) value.coerceIn(-1e9, 1e9).roundToInt() else fallback

    private fun safeRoundToInt(value: Float, fallback: Int = 0): Int =
        if (value.isFinite()) value.coerceIn(-1e9f, 1e9f).roundToInt() else fallback

    fun detectPlaybackSpeechBoundsMs(
        file: File?,
        engineMode: AcousticEngineMode = defaultEngineMode
    ): Pair<Int, Int>? {
        if (file == null || !file.exists() || file.length() <= 44L) return null
        val engineTag = effectiveEngineTag(engineMode)
        val cacheKey = "${engineTag}_${file.absolutePath}_${file.lastModified()}_${file.length()}"
        playbackSpeechBoundsCache[cacheKey]?.let { cached ->
            return if (cached.first < 0 || cached.second <= cached.first) null else cached
        }

        val decoded = WavPcmDecoder.decodeMonoFloat(file) ?: return null
        val pcm = decoded.samples
        val sr = decoded.header.sampleRate.coerceIn(8000, 192000)
        val totalMs = ((pcm.size.toLong() * 1000L) / sr.toLong()).toInt()
        if (totalMs < 280) {
            playbackSpeechBoundsCache[cacheKey] = -1 to -1
            return null
        }

        if (isSmartEngineActive(engineMode)) {
            val vad = runCatching { AcousticAlignPlatformBridge.detectSpeechVadV2(pcm, sr) }.getOrNull()
            if (vad != null && vad.segments.isNotEmpty()) {
                val vadTotalMs = if (vad.durationSec.isFinite() && vad.durationSec > 0.05) {
                    safeRoundToInt(vad.durationSec * 1000.0, totalMs)
                } else {
                    totalMs
                }
                if (vadTotalMs >= 280) {
                    val firstSegStart = vad.segments.first().startSec
                    val lastSegEnd = vad.segments.last().endSec
                    if (firstSegStart.isFinite() && lastSegEnd.isFinite()) {
                        val firstStartMs = safeRoundToInt(firstSegStart * 1000.0, 0).coerceIn(0, vadTotalMs)
                        val lastEndMs = safeRoundToInt(lastSegEnd * 1000.0, vadTotalMs).coerceIn(firstStartMs, vadTotalMs)
                        if (lastEndMs - firstStartMs >= 40) {
                            val startMs = (firstStartMs - 85).coerceAtLeast(0)
                            val endMs = (lastEndMs + 135).coerceAtMost(vadTotalMs)
                            if (endMs - startMs >= 200) {
                                val trimmedEnough = startMs >= 60 || (vadTotalMs - endMs) >= 80
                                val bounds = if (trimmedEnough) startMs to endMs else 0 to vadTotalMs
                                playbackSpeechBoundsCache[cacheKey] = bounds
                                return bounds
                            }
                        }
                    }
                }
            }
        }

        val frameSamples = (sr / 100).coerceAtLeast(1) // 10ms frames
        val frameCount = pcm.size / frameSamples
        if (frameCount < 10) {
            playbackSpeechBoundsCache[cacheKey] = -1 to -1
            return null
        }

        val frameRms = FloatArray(frameCount)
        for (f in 0 until frameCount) {
            val base = f * frameSamples
            var sumSq = 0.0
            for (i in 0 until frameSamples) {
                val s = pcm[base + i].toDouble()
                sumSq += s * s
            }
            frameRms[f] = sqrt(sumSq / frameSamples).toFloat()
        }

        val sorted = frameRms.copyOf()
        sorted.sort()
        val noiseFloor = sorted[(frameCount * 0.15f).toInt().coerceIn(0, frameCount - 1)]
        val peakRms = sorted[(frameCount * 0.96f).toInt().coerceIn(0, frameCount - 1)]

        if (peakRms < 0.008f || peakRms <= noiseFloor * 1.6f) {
            playbackSpeechBoundsCache[cacheKey] = -1 to -1
            return null
        }

        val threshold = maxOf(noiseFloor * 2.5f, peakRms * 0.065f, 0.005f)
        val strongThreshold = threshold * 1.45f

        var firstSpeechFrame = -1
        for (f in 0 until frameCount) {
            val hit = frameRms[f] >= strongThreshold ||
                (frameRms[f] >= threshold && f + 1 < frameCount && frameRms[f + 1] >= threshold)
            if (hit) {
                firstSpeechFrame = f
                break
            }
        }
        var lastSpeechFrame = -1
        for (f in frameCount - 1 downTo 0) {
            val hit = frameRms[f] >= strongThreshold ||
                (frameRms[f] >= threshold && f - 1 >= 0 && frameRms[f - 1] >= threshold)
            if (hit) {
                lastSpeechFrame = f
                break
            }
        }

        if (firstSpeechFrame < 0 || lastSpeechFrame < firstSpeechFrame) {
            playbackSpeechBoundsCache[cacheKey] = -1 to -1
            return null
        }

        // Preserve generous phonetic onset/offset margins (-85ms / +135ms)
        val startMs = (firstSpeechFrame * 10 - 85).coerceAtLeast(0)
        val endMs = ((lastSpeechFrame + 1) * 10 + 135).coerceAtMost(totalMs)
        if (endMs - startMs < 200) {
            playbackSpeechBoundsCache[cacheKey] = -1 to -1
            return null
        }

        val trimmedEnough = startMs >= 60 || (totalMs - endMs) >= 80
        val bounds = if (trimmedEnough) startMs to endMs else 0 to totalMs
        playbackSpeechBoundsCache[cacheKey] = bounds
        return bounds
    }

    fun analyze(
        file: File,
        isFemale: Boolean,
        segmentCount: Int = 1,
        pitchRange: Pair<Float, Float>? = null,
        segmentLabels: List<String> = emptyList(),
        engineMode: AcousticEngineMode = defaultEngineMode
    ): AnalysisResult? {
        return analyzeByGender(
            file = file,
            speakerGender = if (isFemale) "女" else "男",
            segmentCount = segmentCount,
            pitchRange = pitchRange,
            segmentLabels = segmentLabels,
            engineMode = engineMode
        )
    }

    /**
     * Inclusive, self-adapting acoustic DSP analysis pipeline:
     * 1. Adaptive VAD trimming & SNR calculation
     * 2. Boersma-style Hann-windowed Autocorrelation F0 tracking with octave-cost & zero-crossing guard
     * 3. Consonant onset/offset micro-prosody trimming + 5-point median/moving-average contour smoothing
     * 4. Multi-feature vowel-core Creaky Voice (Vocal Fry) detection (immune to single-frame pitch jumps & low-tone tails)
     * 5. Praat-grade anti-aliased LPC + Complex Polynomial Root (Durand-Kerner) + Voice-Bar-Suppressed Formant (F1, F2) tracking
     */
    fun analyzeByGender(
        file: File,
        speakerGender: String?,
        segmentCount: Int = 1,
        pitchRange: Pair<Float, Float>? = null,
        segmentLabels: List<String> = emptyList(),
        speakerMedianVoicedMs: Int = -1,
        engineMode: AcousticEngineMode = defaultEngineMode,
        deferFlush: Boolean = false
    ): AnalysisResult? {
        analyzeByGenderCallCountForTest.incrementAndGet()
        if (!file.exists() || file.length() <= 44L) return null
        val normGender = speakerGender?.trim() ?: ""
        val labelSig = segmentLabels.joinToString("|")
        val engineTag = effectiveEngineTag(engineMode)
        val pMin = pitchRange?.first?.toInt() ?: -1
        val pMax = pitchRange?.second?.toInt() ?: -1
        val key = CacheKey(
            path = "v6|$engineTag|$normGender|$labelSig|${file.absolutePath}",
            lastModified = file.lastModified(),
            fileLength = file.length(),
            genderKey = normGender,
            segmentCount = segmentCount,
            pitchMin = pMin,
            pitchMax = pMax,
            medianDurMs = speakerMedianVoicedMs
        )
        analysisCache[key]?.let { return it }

        val diskKey = AcousticFeatureDiskCache.buildAnalysisKey(
            file = file,
            normGender = normGender,
            segmentCount = segmentCount,
            pitchMin = pMin,
            pitchMax = pMax,
            medianDurMs = speakerMedianVoicedMs,
            labelSig = "eng=$engineTag|$labelSig"
        )
        AcousticFeatureDiskCache.getAnalysis(file, diskKey)?.let { diskCached ->
            analysisCache[key] = diskCached
            return diskCached
        }

        val decoded = WavPcmDecoder.decodeMonoFloat(file) ?: return null
        val rawPcm = RawFieldPcm(decoded.samples)
        val pcm = rawPcm.samples
        if (pcm.size < 1024) return null

        val sampleRate = decoded.header.sampleRate.coerceIn(8000, 192000)
        val totalDurationMs = (pcm.size * 1000L / sampleRate).toInt()

        // 1. Short-time RMS & Peak in 1024-sample blocks (23.2ms)
        val blockSize = 1024
        val blockCount = (pcm.size / blockSize).coerceAtLeast(1)

        val blockRms = FloatArray(blockCount)
        var maxBlockRms = 0f
        var globalPeak = 0f

        for (b in 0 until blockCount) {
            var sumSquare = 0.0
            val offset = b * blockSize
            val endIdx = (offset + blockSize).coerceAtMost(pcm.size)
            for (i in offset until endIdx) {
                val v = pcm[i]
                val absV = abs(v)
                if (absV > globalPeak) globalPeak = absV
                sumSquare += v * v
            }
            val rms = sqrt(sumSquare / (endIdx - offset).coerceAtLeast(1)).toFloat()
            blockRms[b] = rms
            if (rms > maxBlockRms) maxBlockRms = rms
        }

        // 2. Adaptive Voice Activity Detection (VAD) — zero-boxing primitive scan excluding cold-start dither/zero blocks
        val physBuf = FloatArray(blockCount)
        var physCount = 0
        for (b in 0 until blockCount) {
            val r = blockRms[b]
            if (r > 1.5e-4f) physBuf[physCount++] = r
        }
        if (physCount == 0) {
            for (b in 0 until blockCount) physBuf[b] = blockRms[b]
            physCount = blockCount
        }
        java.util.Arrays.sort(physBuf, 0, physCount)
        val floorTake = (physCount * 0.2).toInt().coerceAtLeast(1)
        var floorSum = 0.0
        for (i in 0 until floorTake) floorSum += physBuf[i]
        val noiseFloorEstimate = (floorSum / floorTake).toFloat()
        val vadThreshold = maxOf(noiseFloorEstimate * 2.5f, maxBlockRms * 0.10f, 0.003f)

        var speechSqSum = 0.0
        var speechCount = 0
        var physSqSum = 0.0
        var noiseSqSum = 0.0
        var noiseCount = 0
        for (b in 0 until blockCount) {
            val r = blockRms[b].toDouble()
            val r2 = r * r
            if (blockRms[b] >= vadThreshold) {
                speechSqSum += r2
                speechCount++
            }
        }
        for (i in 0 until physCount) {
            val r = physBuf[i].toDouble()
            val r2 = r * r
            physSqSum += r2
            if (physBuf[i] < vadThreshold) {
                noiseSqSum += r2
                noiseCount++
            }
        }

        val activeRmsMean = if (speechCount > 0) {
            sqrt(speechSqSum / speechCount).toFloat()
        } else {
            sqrt(physSqSum / physCount.coerceAtLeast(1)).toFloat()
        }
        val noiseRmsMean = if (noiseCount > 0) {
            sqrt(noiseSqSum / noiseCount).toFloat()
        } else {
            noiseFloorEstimate.coerceAtLeast(1e-5f)
        }

        val intensityDbfs = (20.0 * log10(activeRmsMean.toDouble().coerceAtLeast(3e-5))).toFloat().coerceIn(-90f, 0f)
        val peakDbfs = (20.0 * log10(globalPeak.toDouble().coerceAtLeast(3e-5))).toFloat().coerceIn(-90f, 0f)

        val snrDb = (20.0 * log10(activeRmsMean.toDouble().coerceAtLeast(1e-5) / noiseRmsMean.toDouble().coerceAtLeast(1e-5)))
            .toFloat().coerceIn(0f, 65f)

        // Locate active speech start and end sample indices (offline acoustic VAD reusing decoded mono PCM)
        val firstSpeechBlock = blockRms.indexOfFirst { it >= vadThreshold }.takeIf { it >= 0 } ?: 0
        val lastSpeechBlock = blockRms.indexOfLast { it >= vadThreshold }.takeIf { it >= firstSpeechBlock } ?: (blockCount - 1)
        var speechStartSample = (firstSpeechBlock * blockSize).coerceAtLeast(0)
        var speechEndSample = ((lastSpeechBlock + 1) * blockSize).coerceAtMost(pcm.size)
        var rawVadHadSegments = false

        if (isSmartEngineActive(engineMode)) {
            val vad = runCatching { AcousticAlignPlatformBridge.detectSpeechVadV2(rawPcm.samples, sampleRate) }.getOrNull()
            if (vad != null && vad.segments.isNotEmpty()) {
                val firstStartSec = vad.segments.first().startSec
                val lastEndSec = vad.segments.last().endSec
                if (firstStartSec.isFinite() && lastEndSec.isFinite()) {
                    val nStart = safeRoundToInt(firstStartSec * sampleRate, 0)
                        .coerceIn(0, (pcm.size - 1).coerceAtLeast(0))
                    val nEnd = safeRoundToInt(lastEndSec * sampleRate, pcm.size)
                        .coerceIn((nStart + 1).coerceAtMost(pcm.size), pcm.size)
                    val minValidSamples = safeRoundToInt(sampleRate * 0.04, 128).coerceAtLeast(128)
                    if (nEnd - nStart >= minValidSamples) {
                        speechStartSample = nStart
                        speechEndSample = nEnd
                        rawVadHadSegments = true
                    }
                }
            }
        }

        // 3. Praat-grade Boersma (1993) Hann-Windowed ACF + Viterbi Global F0 Tracking
        // Sample-rate-adaptive (40ms window, 10ms hop), DC-removed, FFT-accelerated,
        // eliminating octave-halving/doubling without corrupting genuine low-register Tone 3 / Tone 4 tails.
        val rawPitchTrack = extractBoersmaViterbiPitchTrack(
            pcm = rawPcm.samples,
            sampleRate = sampleRate,
            normGender = normGender,
            pitchRange = pitchRange
        )

        // 3b. Phase 2 Gated SwiftF0 Joint-Viterbi Fusion & High-Noise Auxiliary Denoised F0 Recovery:
        // - Clean recordings short-circuit in <0.05ms and return rawPitchTrack untouched (bit-for-bit identical).
        // - Auxiliary denoising is strictly isolated in-memory for F0 recovery; raw physical ACF/subharmonic,
        //   formants (F1-F3), wideband spectrograms, Jitter/Shimmer, and creak strictly stay on RawFieldPcm.
        val enhancement = enhancePitchTrackWithNeuralAndAuxDenoise(
            rawPcm = rawPcm,
            sampleRate = sampleRate,
            normGender = normGender,
            pitchRange = pitchRange,
            rawTrack = rawPitchTrack,
            snrDb = snrDb,
            speechStartSample = speechStartSample,
            speechEndSample = speechEndSample,
            engineMode = engineMode,
            rawVadHadSegments = rawVadHadSegments,
            allowExtremeLowSnrVadFallback = !rawVadHadSegments && snrDb < 6.0f && rawPitchTrack.voicedPitchList.size < 3
        )
        val pitchTrack = enhancement.track
        if (enhancement.fallbackSpeechStartSample != null && enhancement.fallbackSpeechEndSample != null) {
            speechStartSample = enhancement.fallbackSpeechStartSample
            speechEndSample = enhancement.fallbackSpeechEndSample
        }

        val hopSize = pitchTrack.hopSize
        val totalFrames = pitchTrack.totalFrames
        val framePitchHz = pitchTrack.framePitchHz
        val frameMaxAcf = pitchTrack.frameMaxAcf // Always physical raw-PCM ACF (never overwritten by NN/denoise)
        val frameConfidence = pitchTrack.frameConfidence
        val framePitchSource = pitchTrack.framePitchSource
        val frameRmsArr = pitchTrack.frameRmsArr
        val frameSubharmonicRatio = pitchTrack.frameSubharmonicRatio
        val frameIsVoicedSeq = pitchTrack.frameIsVoicedSeq
        val maxVoicedFrameRms = pitchTrack.maxVoicedFrameRms
        val smoothedVoicedPitches = pitchTrack.voicedPitchList

        val isValidVoiced = smoothedVoicedPitches.size >= 3
        val voicedDurationMs = ((smoothedVoicedPitches.size * hopSize) * 1000L / sampleRate).toInt()

        // 4. Pitch-synchronous Glottal Pulse Jitter (local %) and Shimmer (local %) — strictly on RawFieldPcm
        val pitchMean = if (isValidVoiced) smoothedVoicedPitches.average().toFloat() else 0f
        val sortedPitches = smoothedVoicedPitches.sorted()
        val pitchMin = if (isValidVoiced) sortedPitches[(sortedPitches.size * 0.05).toInt()] else 0f
        val pitchMax = if (isValidVoiced) sortedPitches[(sortedPitches.size * 0.95).toInt().coerceAtMost(sortedPitches.size - 1)] else 0f
        val pitchRangeText = if (isValidVoiced) {
            S.acoustics.pitchRangeFormat.withArgs(
                "min" to String.format(Locale.US, "%.0f", pitchMin),
                "max" to String.format(Locale.US, "%.0f", pitchMax)
            )
        } else {
            S.acoustics.noVoicedDetected
        }

        // Preserve exact raw-signal F0 anchor for physical red-line metrics (Jitter/Shimmer/F1-F3)
        // when raw Boersma already succeeded, ensuring auxiliary F0 denoising cannot drift those metrics.
        val rawIsValidVoiced = rawPitchTrack.voicedPitchList.size >= 3
        val rawPhysicalPitchMean = if (rawIsValidVoiced) rawPitchTrack.voicedPitchList.average().toFloat() else pitchMean

        val (jitterPercent, shimmerPercent) = if (isValidVoiced) {
            computePitchSynchronousPerturbation(rawPcm, speechStartSample, speechEndSample, rawPhysicalPitchMean, sampleRate)
        } else {
            0f to 0f
        }

        // 5. Hybrid Acoustic-Orthographic Multi-Syllable Detection & Single-Forward SegNetV2 Profile Extraction
        // (Executed before creaky-voice, TBU pitch, and formant analysis so all three reuse the same profile.)
        val hasErhuaHint = segmentLabels.size >= 2 &&
            (segmentLabels.last() == "儿" || segmentLabels.last() == "兒") &&
            segmentLabels[segmentLabels.size - 2] !in ERHUA_NON_FUSING_PREFIXES
        val segResult = detectAndAlignSyllableSegmentsWithProfile(
            pcm = rawPcm.samples,
            startSample = speechStartSample,
            endSample = speechEndSample,
            expectedCountHint = segmentCount,
            sampleRate = sampleRate,
            labels = segmentLabels,
            frameIsVoicedSeq = if (rawIsValidVoiced) rawPitchTrack.frameIsVoicedSeq else frameIsVoicedSeq,
            hopSize = hopSize,
            hasErhuaSuffix = hasErhuaHint,
            wavFile = file,
            engineMode = engineMode,
            wantAcousticProfile = true
        )
        val syllableBounds = segResult.bounds
        val syllableAcousticProfile = segResult.acousticProfile

        // 6. Redesigned Multi-Feature Vowel-Core Creaky Voice (Vocal Fry) Detector
        // Always consumes untouched raw-PCM physical frameMaxAcf & frameSubharmonicRatio so neural F0
        // filling of creaky valleys both preserves continuous F0 AND retains authentic creaky-voice alerts.
        val creakyBreaks = detectSustainedVowelCoreCreak(
            frameIsVoicedSeq = frameIsVoicedSeq,
            framePitchHz = framePitchHz,
            frameMaxAcf = frameMaxAcf,
            frameRmsArr = frameRmsArr,
            frameSubharmonicRatio = frameSubharmonicRatio,
            maxVoicedFrameRms = maxVoicedFrameRms,
            medianF0 = if (sortedPitches.isNotEmpty()) sortedPitches[sortedPitches.size / 2] else 0f,
            jitterPercent = jitterPercent,
            shimmerPercent = shimmerPercent,
            acousticProfile = syllableAcousticProfile,
            hopSize = hopSize,
            frameSize = pitchTrack.frameSize,
            sampleRate = sampleRate,
            framePitchSource = framePitchSource,
            snrDb = snrDb
        )

        // Determine vocal register adaptively from actual detected pitchMean (or gender hint if unvoiced)
        val isHighRegister = when {
            isValidVoiced -> pitchMean >= 170f
            normGender == "女" -> true
            else -> false
        }
        val isMidRegister = when {
            isValidVoiced -> pitchMean in 140f..185f && normGender != "男" && normGender != "女"
            normGender != "男" && normGender != "女" -> true
            else -> false
        }
        val rawIsHighRegister = when {
            rawIsValidVoiced -> rawPhysicalPitchMean >= 170f
            isValidVoiced -> pitchMean >= 170f
            normGender == "女" -> true
            else -> false
        }
        val rawIsMidRegister = when {
            rawIsValidVoiced -> rawPhysicalPitchMean in 140f..185f && normGender != "男" && normGender != "女"
            isValidVoiced -> pitchMean in 140f..185f && normGender != "男" && normGender != "女"
            normGender != "男" && normGender != "女" -> true
            else -> false
        }

        val isPitchCalibrated = pitchRange != null && pitchRange.first > 40f && pitchRange.second > pitchRange.first + 15f
        // Physiological register anchor so that when a word is uncalibrated, a High Level (55) or
        // Low Level (11) tone sits at its true register height instead of always centering at 0.50 ([33]).
        val regNormFloor = when {
            normGender == "女" || (normGender != "男" && isHighRegister) -> 142f
            normGender == "男" -> 86f
            isMidRegister -> 112f
            else -> 95f
        }
        val regNormCeil = when {
            normGender == "女" || (normGender != "男" && isHighRegister) -> 305f
            normGender == "男" -> 192f
            isMidRegister -> 248f
            else -> 220f
        }
        val refMinHz = if (isPitchCalibrated) {
            pitchRange!!.first
        } else if (isValidVoiced) {
            val blendedFloor = (pitchMean * 0.72f + regNormFloor) * 0.5f
            // Allow single-word low-falling / creaky trajectories down to 47 Hz without clipping,
            // while speaker corpus calibration (extractQuickPitchSummary / resolveSpeakerCorpusStats)
            // strictly maintains the classic 60..500 Hz modal floor.
            minOf(pitchMin * 0.92f, blendedFloor).coerceAtLeast(47f)
        } else {
            regNormFloor
        }
        val refMaxHz = if (isPitchCalibrated) {
            pitchRange!!.second
        } else if (isValidVoiced) {
            val blendedCeil = (pitchMean * 1.28f + regNormCeil) * 0.5f
            maxOf(pitchMax * 1.06f, blendedCeil).coerceAtLeast(refMinHz + 42f)
        } else {
            regNormCeil
        }

        val effectiveSegmentCount = syllableBounds.size.coerceAtLeast(1)
        val segmentsList = syllableBounds.map { (sIdx, eIdx, label) ->
            SegmentInterval(
                startSec = sIdx.toDouble() / sampleRate,
                endSec = eIdx.toDouble() / sampleRate,
                label = label
            )
        }

        // Extract 5 contour points per syllable using logarithmic T-value formula,
        // with neural TBU purification (preserving voiced nasal codas -m/-n/-ng!) or amplitude-weighted
        // consonant onset perturbation & breathy tail trimming, plus Checked Tone and Neutral Tone detection.
        val logMin = log10(refMinHz.toDouble().coerceAtLeast(40.0))
        val logMax = log10(refMaxHz.toDouble().coerceAtLeast(refMinHz + 20.0))
        val logSpan = (logMax - logMin).coerceAtLeast(0.08)

        val contourPoints = mutableListOf<Float>()
        val perSyllableCheckedFlags = mutableListOf<Boolean>()
        val perSyllableNeutralFlags = mutableListOf<Boolean>()
        val perSyllableVoicedMs = mutableListOf<Int>()
        val perSyllableDurRatios = mutableListOf<Float>()
        val pointsPerSeg = 5
        val refMedianDurMs = if (speakerMedianVoicedMs >= 160) speakerMedianVoicedMs else 285

        data class RawSyllableAcousticSlice(
            val segStartSample: Int,
            val segEndSample: Int,
            val label: String,
            val voicedFrameIndices: List<Int>,
            val segVoicedMs: Int,
            val segPeakRms: Float,
            val isAbruptCoda: Boolean,
            val useNeuralTbu: Boolean
        )

        if (isValidVoiced) {
            val rawSlices = syllableBounds.map { (segStartSample, segEndSample, lbl) ->
                val segStartSec = segStartSample.toDouble() / sampleRate
                val segEndSec = segEndSample.toDouble() / sampleRate
                val sylNeuralConf = FormantTrajectoryAndSpectrogramExtractor.computeNeuralSyllableConfidence(
                    profile = syllableAcousticProfile,
                    startSec = segStartSec,
                    endSec = segEndSec
                )
                val activeSylProfile = if (sylNeuralConf >= 0.25f) syllableAcousticProfile else null
                val useNeuralTbu = activeSylProfile != null

                val maxFrameIdx = (totalFrames - 1).coerceAtLeast(0)
                val startFrame = if (useNeuralTbu) {
                    ((segStartSample - pitchTrack.frameSize * 0.5) / hopSize).roundToInt().coerceIn(0, maxFrameIdx)
                } else {
                    (segStartSample / hopSize).coerceIn(0, maxFrameIdx)
                }
                val endFrame = if (useNeuralTbu) {
                    ((segEndSample - pitchTrack.frameSize * 0.5) / hopSize).roundToInt().coerceIn(startFrame, maxFrameIdx)
                } else {
                    (segEndSample / hopSize).coerceIn(startFrame, maxFrameIdx)
                }

                val voicedFrameIndices = ArrayList<Int>()
                var segPeakRms = 1e-4f
                for (f in startFrame..endFrame) {
                    if (frameIsVoicedSeq[f] && framePitchHz[f] > 0f) {
                        voicedFrameIndices.add(f)
                        if (frameRmsArr[f] > segPeakRms) segPeakRms = frameRmsArr[f]
                    }
                }
                // If a weak neutral syllable had low ACF periodicity, also inspect raw active frames for peak RMS
                if (voicedFrameIndices.isEmpty()) {
                    for (f in startFrame..endFrame) {
                        if (frameRmsArr[f] > segPeakRms) segPeakRms = frameRmsArr[f]
                    }
                }

                val segVoicedMs = ((voicedFrameIndices.size * hopSize) * 1000L / sampleRate).toInt()
                val lastVoicedIdx = voicedFrameIndices.lastOrNull() ?: endFrame
                val postCodaIdx = (lastVoicedIdx + 2).coerceAtMost(maxFrameIdx)
                val postCodaRms = frameRmsArr.getOrElse(postCodaIdx) { 0f }
                val hasStopClosureEvidence = if (activeSylProfile != null) {
                    hasPostVoicedStopClosureEvidence(
                        profile = activeSylProfile,
                        lastVoicedFrameIdx = lastVoicedIdx,
                        hopSize = hopSize,
                        frameSize = pitchTrack.frameSize,
                        sampleRate = sampleRate
                    )
                } else {
                    false
                }
                val isAbruptCoda = (postCodaRms <= segPeakRms * 0.24f) || hasStopClosureEvidence

                RawSyllableAcousticSlice(
                    segStartSample = segStartSample,
                    segEndSample = segEndSample,
                    label = lbl,
                    voicedFrameIndices = voicedFrameIndices,
                    segVoicedMs = segVoicedMs,
                    segPeakRms = segPeakRms,
                    isAbruptCoda = isAbruptCoda,
                    useNeuralTbu = useNeuralTbu
                )
            }

            val maxWordSegPeakRms = rawSlices.maxOfOrNull { it.segPeakRms }?.coerceAtLeast(1e-4f) ?: 1e-4f
            val maxWordSegVoicedMs = rawSlices.maxOfOrNull { it.segVoicedMs }?.coerceAtLeast(80) ?: 200

            rawSlices.forEachIndexed { sIdx, slice ->
                val durRatio = (slice.segVoicedMs.toFloat() / refMedianDurMs.toFloat()).coerceIn(0.20f, 1.80f)

                // Neutral / Unstressed Syllable (轻声): non-initial, markedly shorter AND weaker in amplitude than primary stressed syllable
                val isNeutralSyllable = effectiveSegmentCount >= 2 && sIdx >= 1 && (
                    (slice.segVoicedMs in 12..135 &&
                        slice.segVoicedMs <= maxWordSegVoicedMs * 0.48f &&
                        slice.segPeakRms <= maxWordSegPeakRms * 0.54f) ||
                        (slice.voicedFrameIndices.size <= 2 && slice.segPeakRms <= maxWordSegPeakRms * 0.60f)
                )

                // Checked / Entering Short Tone (入声 / 促声): short voiced rime with strong modal intensity & abrupt stop cutoff
                val isCheckedSyllable = !isNeutralSyllable &&
                    slice.voicedFrameIndices.isNotEmpty() &&
                    slice.segVoicedMs in 32..168 &&
                    slice.segPeakRms >= maxWordSegPeakRms * 0.45f &&
                    ((speakerMedianVoicedMs >= 195 && slice.segVoicedMs <= speakerMedianVoicedMs * 0.58f) ||
                        (slice.segVoicedMs <= 135 && slice.isAbruptCoda))

                perSyllableNeutralFlags.add(isNeutralSyllable)
                perSyllableCheckedFlags.add(isCheckedSyllable)
                perSyllableVoicedMs.add(slice.segVoicedMs)
                perSyllableDurRatios.add(durRatio)

                // Preserve falling tails (Tone 4) and rising tails (Tone 2) down to 8% peak RMS with
                // decoupled frameConfidence guard (so neural-rescued creaky/noisy frames pass while
                // raw physical frameMaxAcf remains untouched for creaky-voice quality alerts).
                val ampThreshold = slice.segPeakRms * 0.08f
                val rawCoreIndices = slice.voicedFrameIndices.filter {
                    frameRmsArr[it] >= ampThreshold && frameConfidence[it] >= 0.42f
                }.ifEmpty { slice.voicedFrameIndices }

                val neuralTbuIndices = if (slice.useNeuralTbu && syllableAcousticProfile != null) {
                    refineToneCoreFramesWithProfile(
                        candidateFrameIndices = rawCoreIndices,
                        profile = syllableAcousticProfile,
                        hopSize = hopSize,
                        frameSize = pitchTrack.frameSize,
                        sampleRate = sampleRate,
                        isShortTone = isCheckedSyllable || isNeutralSyllable
                    )
                } else {
                    null
                }

                val energyCoreIndices = if (neuralTbuIndices != null) {
                    neuralTbuIndices
                } else {
                    // Classic DSP: skip weak initial voiced-sonorant/nasal onset ramp (< 42% peak RMS, capped at 28%)
                    val maxOnsetSkip = (rawCoreIndices.size * 0.28f).toInt()
                    var onsetStart = 0
                    while (onsetStart < maxOnsetSkip && frameRmsArr[rawCoreIndices[onsetStart]] < slice.segPeakRms * 0.42f) {
                        onsetStart++
                    }
                    if (onsetStart < rawCoreIndices.size) {
                        rawCoreIndices.subList(onsetStart, rawCoreIndices.size)
                    } else {
                        rawCoreIndices
                    }
                }

                val rawSegVoiced = energyCoreIndices.map { framePitchHz[it] }
                val cleanedSeg = cleanAndSmoothPitchSequence(rawSegVoiced)
                val sourcePitches = when {
                    cleanedSeg.size >= 2 -> cleanedSeg
                    rawSegVoiced.isNotEmpty() -> rawSegVoiced
                    else -> listOf(smoothedVoicedPitches.lastOrNull() ?: pitchMean)
                }

                // When neural TBU locked rime onset & preserved nasal coda tail, tighten blind trim to headTrim=1, tailTrim=0;
                // otherwise retain classic 7% head / 4% tail trim.
                val corePitches = if (neuralTbuIndices != null) {
                    if (!isCheckedSyllable && !isNeutralSyllable && sourcePitches.size >= 8) {
                        sourcePitches.subList(1, sourcePitches.size)
                    } else {
                        sourcePitches
                    }
                } else if (isCheckedSyllable || isNeutralSyllable) {
                    if (sourcePitches.size >= 5) sourcePitches.subList(1, sourcePitches.size) else sourcePitches
                } else if (sourcePitches.size >= 10) {
                    val headTrim = (sourcePitches.size * 0.07f).roundToInt().coerceAtLeast(1)
                    val tailTrim = (sourcePitches.size * 0.04f).roundToInt().coerceAtLeast(0)
                    if (sourcePitches.size - headTrim - tailTrim >= 4) {
                        sourcePitches.subList(headTrim, sourcePitches.size - tailTrim)
                    } else {
                        sourcePitches
                    }
                } else {
                    sourcePitches
                }

                for (i in 0 until pointsPerSeg) {
                    val pos = i.toDouble() / (pointsPerSeg - 1) * (corePitches.size - 1)
                    val idx0 = pos.toInt().coerceIn(0, corePitches.size - 1)
                    val idx1 = (idx0 + 1).coerceIn(0, corePitches.size - 1)
                    val frac = (pos - idx0).toFloat()
                    val interpHz = corePitches[idx0] * (1f - frac) + corePitches[idx1] * frac
                    val tNorm = ((log10(interpHz.toDouble()) - logMin) / logSpan).toFloat().coerceIn(0.02f, 0.98f)
                    contourPoints.add(tNorm)
                }
            }
        }

        val wordIsCheckedTone = perSyllableCheckedFlags.size == 1 && perSyllableCheckedFlags.first()
        val wordCheckedRatio = perSyllableDurRatios.firstOrNull() ?: 1.0f

        // Derive Chao 5-level tone numbers (1..5) and contour classification per syllable from real log-F0 curve
        val syllableToneNumbersList = mutableListOf<String>()
        val (chaoToneNumbers, toneCode, toneDesc, toneTrajectory) = if (
            isValidVoiced && effectiveSegmentCount > 1 && contourPoints.size >= effectiveSegmentCount * pointsPerSeg
        ) {
            val perSyllableQuads = (0 until effectiveSegmentCount).map { sIdx ->
                val slice = contourPoints.subList(sIdx * pointsPerSeg, (sIdx + 1) * pointsPerSeg)
                val sylNeutral = perSyllableNeutralFlags.getOrElse(sIdx) { false }
                val sylChecked = perSyllableCheckedFlags.getOrElse(sIdx) { false }
                if (sylNeutral) {
                    val midNorm = 0.25f * slice[1] + 0.50f * slice[2] + 0.25f * slice[3]
                    val dNeutral = ((midNorm.coerceIn(0f, 0.9999f)) * 5f).toInt().coerceIn(0, 4) + 1
                    val chaoNeutral = "·$dNeutral"
                    ToneClassificationQuad(
                        chaoNeutral,
                        S.acoustics.toneLightNeutralCode.withArgs("chao" to chaoNeutral),
                        S.acoustics.toneLightNeutralDesc,
                        S.acoustics.toneLightNeutralTrajectory.withArgs("chao" to chaoNeutral)
                    )
                } else {
                    classifyContourRobust(slice, true, isPitchCalibrated, sylChecked)
                }
            }
            perSyllableQuads.forEach { syllableToneNumbersList.add(it.first) }
            val combinedChao = syllableToneNumbersList.joinToString("-")
            val calTag = if (isPitchCalibrated) S.acoustics.calibratedTag else S.acoustics.singleWordEstimateTag
            val perSylDesc = perSyllableQuads.mapIndexed { idx, q ->
                val lbl = syllableBounds[idx].third
                val suffix = when {
                    perSyllableNeutralFlags.getOrElse(idx) { false } -> S.acoustics.neutralFlagShort
                    perSyllableCheckedFlags.getOrElse(idx) { false } -> S.acoustics.checkedFlagShort
                    else -> ""
                }
                "$lbl[${q.first}$suffix]"
            }.joinToString(" · ")
            val sylCountPrefix = when (effectiveSegmentCount) {
                2 -> S.acoustics.disyllabicSandhiTitle
                3 -> S.acoustics.trisyllabicSandhiTitle
                else -> S.acoustics.polysyllabicSandhiTitle.withArgs("count" to effectiveSegmentCount)
            }
            ToneClassificationQuad(
                combinedChao,
                "$sylCountPrefix [$combinedChao]",
                "$perSylDesc ($calTag)",
                S.acoustics.perSyllableMeasuredTrajectory.withArgs("detail" to perSylDesc)
            )
        } else {
            val singleQuad = classifyContourRobust(contourPoints, isValidVoiced, isPitchCalibrated, wordIsCheckedTone)
            if (singleQuad.first != "--") {
                syllableToneNumbersList.add(singleQuad.first)
            }
            singleQuad
        }

        // 7. Dynamic 9-Anchor LPC + Viterbi Formant Trajectory Extraction (strictly on RawFieldPcm)
        val speakerF1List = mutableListOf<Int>()
        val speakerF2List = mutableListOf<Int>()
        val speakerF3List = mutableListOf<Int>()
        val trajectoriesList = mutableListOf<SyllableFormantTrajectory>()

        if (isValidVoiced) {
            syllableBounds.forEachIndexed { sylIdx, (segStartSample, segEndSample, sylLabel) ->
                val traj = FormantTrajectoryAndSpectrogramExtractor.extractSyllableFormantTrajectory(
                    pcm = rawPcm,
                    segStart = segStartSample,
                    segEnd = segEndSample,
                    sampleRate = sampleRate,
                    syllableIndex = sylIdx,
                    syllableLabel = sylLabel,
                    syllableMeanF0 = rawPhysicalPitchMean,
                    isHighRegister = rawIsHighRegister,
                    isMidRegister = rawIsMidRegister,
                    acousticProfile = syllableAcousticProfile
                )
                if (traj.nucleusF1 > 0 && traj.nucleusF2 > 0) {
                    trajectoriesList.add(traj)
                    speakerF1List.add(traj.nucleusF1)
                    speakerF2List.add(traj.nucleusF2)
                    speakerF3List.add(traj.nucleusF3)
                } else {
                    val (f1Fallback, f2Fallback) = extractFormantsPraatLPC(
                        pcm = rawPcm,
                        segStart = segStartSample,
                        segEnd = segEndSample,
                        sampleRate = sampleRate,
                        syllableMeanF0 = rawPhysicalPitchMean,
                        isHighRegister = rawIsHighRegister,
                        isMidRegister = rawIsMidRegister,
                        acousticProfile = syllableAcousticProfile
                    )
                    speakerF1List.add(f1Fallback)
                    speakerF2List.add(f2Fallback)
                    speakerF3List.add(0)
                    if (f1Fallback > 0 && f2Fallback > 0) {
                        trajectoriesList.add(
                            SyllableFormantTrajectory(
                                syllableIndex = sylIdx,
                                syllableLabel = sylLabel,
                                vowelType = VowelGlideType.MONOPHTHONG,
                                anchors = emptyList(),
                                onsetF1 = f1Fallback,
                                onsetF2 = f2Fallback,
                                nucleusF1 = f1Fallback,
                                nucleusF2 = f2Fallback,
                                nucleusF3 = 0,
                                targetF1 = f1Fallback,
                                targetF2 = f2Fallback,
                                barkGlideSpan = 0f,
                                trajectoryAngleDeg = 0f,
                                trajectorySummary = S.acoustics.monophthongSteadyNucleusSummary.withArgs(
                                    "f1" to f1Fallback,
                                    "f2" to f2Fallback
                                )
                            )
                        )
                    }
                }
            }
        }

        val result = AnalysisResult(
            isValidVoiced = isValidVoiced,
            intensityDbfs = intensityDbfs,
            peakDbfs = peakDbfs,
            snrDb = snrDb,
            jitterPercent = jitterPercent,
            shimmerPercent = shimmerPercent,
            pitchMean = pitchMean,
            pitchMin = pitchMin,
            pitchMax = pitchMax,
            pitchRange = pitchRangeText,
            isPitchCalibrated = isPitchCalibrated,
            chaoToneNumbers = chaoToneNumbers,
            toneCode = toneCode,
            toneDesc = toneDesc,
            toneTrajectory = toneTrajectory,
            contourPoints = contourPoints,
            rawVoicedPitches = smoothedVoicedPitches,
            speakerF1 = speakerF1List,
            speakerF2 = speakerF2List,
            segmentCount = effectiveSegmentCount,
            segments = segmentsList,
            creakyBreaks = creakyBreaks,
            voicedDurationMs = voicedDurationMs,
            totalDurationMs = totalDurationMs,
            syllableToneNumbers = syllableToneNumbersList,
            speakerF3 = speakerF3List,
            formantTrajectories = trajectoriesList,
            isCheckedTone = wordIsCheckedTone,
            checkedToneRatio = wordCheckedRatio,
            syllableCheckedFlags = perSyllableCheckedFlags,
            syllableNeutralFlags = perSyllableNeutralFlags,
            syllableVoicedMs = perSyllableVoicedMs,
            usedAuxDenoiseForF0 = pitchTrack.usedAuxDenoiseForF0
        )

        analysisCache[key] = result
        AcousticFeatureDiskCache.putAnalysis(file, diskKey, result, deferFlush = deferFlush)
        return result
    }

    fun clearCache() {
        analysisCache.clear()
        envelopeCache.clear()
        playbackSpeechBoundsCache.clear()
        quickPitchCache.clear()
        autoPitchCache.clear()
        AcousticFeatureDiskCache.clearMemoryIndex()
        FormantTrajectoryAndSpectrogramExtractor.clearCache()
        CorpusPhonologyAnalyzer.clearCache()
    }

    /**
     * Scoped invalidation after speaker pitch range calibration changes.
     * Clears only pitch-range-dependent state while keeping pitch-independent caches
     * ([quickPitchCache], [envelopeCache], [playbackSpeechBoundsCache], and the
     * [AcousticFeatureDiskCache] memory index) warm across repeated calibrations.
     */
    fun invalidatePitchCalibrationCaches() {
        autoPitchCache.clear()
        FormantTrajectoryAndSpectrogramExtractor.clearCache()
        CorpusPhonologyAnalyzer.clearCache()
    }

    internal class BoersmaPitchTrack(
        val hopSize: Int,
        val frameSize: Int,
        val totalFrames: Int,
        val sampleRate: Int,
        val searchMinHz: Float,
        val searchMaxHz: Float,
        val noiseFloor: Float,
        val maxFrameRms: Float,
        val framePitchHz: FloatArray,
        val frameMaxAcf: FloatArray,
        val frameRawBestAcf: FloatArray,
        val frameConfidence: FloatArray,
        val framePitchSource: ByteArray,
        val frameRmsArr: FloatArray,
        val frameSubharmonicRatio: FloatArray,
        val frameZcrHz: FloatArray,
        val frameIsVoicedSeq: BooleanArray,
        val maxVoicedFrameRms: Float,
        val voicedPitchList: List<Float>,
        val candStride: Int,
        val candFreq: DoubleArray,
        val candStr: DoubleArray,
        val candRawR: DoubleArray,
        val candSubharm: DoubleArray,
        val candLag: IntArray,
        val candCnt: IntArray,
        val neuralF0Triggered: Boolean = false,
        val usedAuxDenoiseForF0: Boolean = false
    )

    internal data class NeuralF0TriggerDecision(
        val triggerAHighNoise: Boolean,
        val triggerBCreakOrWeakAcf: Boolean,
        val triggerCOctaveJumpOrMiss: Boolean,
        val maxCreakyDropoutRun: Int,
        val weakOrSubharmRatio: Float,
        val octaveJumpCount: Int
    ) {
        val triggered: Boolean get() = triggerAHighNoise || triggerBCreakOrWeakAcf || triggerCOctaveJumpOrMiss

        companion object {
            val NONE = NeuralF0TriggerDecision(
                triggerAHighNoise = false,
                triggerBCreakOrWeakAcf = false,
                triggerCOctaveJumpOrMiss = false,
                maxCreakyDropoutRun = 0,
                weakOrSubharmRatio = 0f,
                octaveJumpCount = 0
            )
        }
    }

    internal data class AlignedNeuralPitchGrid(
        val f0Hz: FloatArray,
        val confidence: FloatArray
    )

    private data class PitchEnhancementOutcome(
        val track: BoersmaPitchTrack,
        val fallbackSpeechStartSample: Int? = null,
        val fallbackSpeechEndSample: Int? = null
    )

    private fun fftRadix2InPlace(re: DoubleArray, im: DoubleArray, n: Int, inverse: Boolean) {
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        val sign = if (inverse) 1.0 else -1.0
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val ang = sign * 2.0 * PI / len
            val wLenRe = cos(ang)
            val wLenIm = sin(ang)
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until half) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe
                    im[i + k + half] = uIm - vIm
                    val nextWRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) {
            val invN = 1.0 / n
            for (i in 0 until n) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }

    private fun runBoersmaViterbiDp(
        totalFrames: Int,
        candStride: Int,
        candFreq: DoubleArray,
        candStr: DoubleArray,
        candCnt: IntArray,
        hopSize: Int,
        sampleRate: Int,
        octaveJumpCost: Double = 0.35,
        voicedUnvoicedCost: Double = 0.14
    ): IntArray {
        val path = IntArray(totalFrames)
        if (totalFrames <= 0) return path
        val invLn2 = 1.0 / ln(2.0)

        val dp = DoubleArray(totalFrames * candStride) { -1e18 }
        val back = IntArray(totalFrames * candStride)
        for (k in 0 until candCnt[0]) {
            dp[k] = candStr[k]
        }

        val dtScale = 0.01 / (hopSize.toDouble() / sampleRate.coerceAtLeast(8000))
        val ojCost = octaveJumpCost * dtScale
        val vuCost = voicedUnvoicedCost * dtScale

        for (f in 1 until totalFrames) {
            val cCurr = candCnt[f]
            val cPrev = candCnt[f - 1]
            val currBase = f * candStride
            val prevBase = (f - 1) * candStride
            for (k in 0 until cCurr) {
                val fk = candFreq[currBase + k]
                var bestVal = -1e18
                var bestP = 0
                for (p in 0 until cPrev) {
                    val fp = candFreq[prevBase + p]
                    val tc = when {
                        fk == 0.0 && fp == 0.0 -> 0.0
                        fk == 0.0 || fp == 0.0 -> vuCost
                        else -> ojCost * abs(ln(fk / fp) * invLn2)
                    }
                    val v = dp[prevBase + p] - tc
                    if (v > bestVal) {
                        bestVal = v
                        bestP = p
                    }
                }
                dp[currBase + k] = bestVal + candStr[currBase + k]
                back[currBase + k] = bestP
            }
        }

        var bestLast = 0
        var bestLastVal = -1e18
        val lastBase = (totalFrames - 1) * candStride
        for (k in 0 until candCnt[totalFrames - 1]) {
            if (dp[lastBase + k] > bestLastVal) {
                bestLastVal = dp[lastBase + k]
                bestLast = k
            }
        }
        path[totalFrames - 1] = bestLast
        for (f in totalFrames - 2 downTo 0) {
            path[f] = back[(f + 1) * candStride + path[f + 1]]
        }
        return path
    }

    /**
     * Praat-grade Boersma (1993) Hann-Windowed Normalized Autocorrelation + Viterbi F0 Tracker:
     * - Sample-rate-adaptive 40ms analysis window and 10ms hop across 16kHz / 24kHz / 44.1kHz / 48kHz.
     * - DC removal + Hann windowing + exact window autocorrelation normalization r_x(lag) = (r_a/r_a0)/r_w.
     * - Top-K candidate selection + global Viterbi dynamic programming with octave-jump & V/UV transition costs.
     * - Sample-rate-invariant ZCR (Hz) fricative rejection.
     * - Preserves the per-frame candidate pool (stride = 8: slot 0 UV, slots 1..5 DSP, slots 6..7 reserved for
     *   gated auxiliary-denoised / SwiftF0 joint-Viterbi fusion without recomputing any FFTs).
     */
    internal fun extractBoersmaViterbiPitchTrack(
        pcm: FloatArray,
        sampleRate: Int,
        normGender: String,
        pitchRange: Pair<Float, Float>?,
        computeSubharmonicRatio: Boolean = true
    ): BoersmaPitchTrack {
        val sr = sampleRate.coerceAtLeast(8000)
        val hopSize = (sr * 0.010).roundToInt().coerceAtLeast(64)
        val frameSize = (sr * 0.040).roundToInt().coerceAtLeast(256)
        val candStride = 8
        if (pcm.size < frameSize) {
            return BoersmaPitchTrack(
                hopSize = hopSize,
                frameSize = frameSize,
                totalFrames = 0,
                sampleRate = sr,
                searchMinHz = 65f,
                searchMaxHz = 480f,
                noiseFloor = 0f,
                maxFrameRms = 0f,
                framePitchHz = FloatArray(0),
                frameMaxAcf = FloatArray(0),
                frameRawBestAcf = FloatArray(0),
                frameConfidence = FloatArray(0),
                framePitchSource = ByteArray(0),
                frameRmsArr = FloatArray(0),
                frameSubharmonicRatio = FloatArray(0),
                frameZcrHz = FloatArray(0),
                frameIsVoicedSeq = BooleanArray(0),
                maxVoicedFrameRms = 0.001f,
                voicedPitchList = emptyList(),
                candStride = candStride,
                candFreq = DoubleArray(0),
                candStr = DoubleArray(0),
                candRawR = DoubleArray(0),
                candSubharm = DoubleArray(0),
                candLag = IntArray(0),
                candCnt = IntArray(0)
            )
        }

        val searchMinHz = if (pitchRange != null && pitchRange.first > 40f) {
            (pitchRange.first * 0.65f).coerceAtLeast(55f)
        } else {
            when (normGender) {
                "女" -> 105f
                "男" -> 65f
                else -> 65f
            }
        }
        val searchMaxHz = if (pitchRange != null && pitchRange.second > 60f) {
            (pitchRange.second * 1.35f).coerceAtMost(550f)
        } else {
            when (normGender) {
                "女" -> 480f
                "男" -> 340f
                else -> 480f
            }
        }

        val minLag = floor(sr / searchMaxHz.toDouble()).toInt().coerceAtLeast(8)
        var maxLag = ceil(sr / searchMinHz.toDouble()).toInt().coerceAtMost((frameSize * 0.72).toInt())
        if (maxLag <= minLag + 2) {
            maxLag = (minLag + 10).coerceAtMost(frameSize - 2)
        }

        val totalFrames = (pcm.size - frameSize) / hopSize + 1
        var nfft = 1
        while (nfft < frameSize * 2) nfft = nfft shl 1

        // Precompute Hann window and its exact normalized autocorrelation r_w(lag)
        val hann = DoubleArray(frameSize) { i ->
            0.5 - 0.5 * cos(2.0 * PI * i / (frameSize - 1).coerceAtLeast(1))
        }
        val fftRe = DoubleArray(nfft)
        val fftIm = DoubleArray(nfft)
        for (i in 0 until frameSize) fftRe[i] = hann[i]
        fftRadix2InPlace(fftRe, fftIm, nfft, inverse = false)
        for (i in 0 until nfft) {
            val mag2 = fftRe[i] * fftRe[i] + fftIm[i] * fftIm[i]
            fftRe[i] = mag2
            fftIm[i] = 0.0
        }
        fftRadix2InPlace(fftRe, fftIm, nfft, inverse = true)
        val rw0 = fftRe[0].coerceAtLeast(1e-12)
        val rw = DoubleArray(maxLag + 2) { lag -> fftRe[lag] / rw0 }

        // Global DC-removed peak and per-frame RMS/Peak
        var globalMeanSum = 0.0
        for (v in pcm) globalMeanSum += v
        val globalMean = globalMeanSum / pcm.size
        var globalPeak = 1e-6
        for (v in pcm) {
            val a = abs(v - globalMean)
            if (a > globalPeak) globalPeak = a
        }

        val frameRmsArr = FloatArray(totalFrames)
        val framePeakArr = DoubleArray(totalFrames)
        val frameMeanArr = DoubleArray(totalFrames)
        var maxFrameRms = 0f
        val physRmsBuf = FloatArray(totalFrames)
        var physRmsCount = 0

        for (f in 0 until totalFrames) {
            val off = f * hopSize
            var meanSum = 0.0
            for (i in 0 until frameSize) meanSum += pcm[off + i]
            val fMean = meanSum / frameSize
            frameMeanArr[f] = fMean
            var sqSum = 0.0
            var lPeak = 0.0
            for (i in 0 until frameSize) {
                val d = pcm[off + i] - fMean
                sqSum += d * d
                val a = abs(d)
                if (a > lPeak) lPeak = a
            }
            val rms = sqrt(sqSum / frameSize).toFloat()
            frameRmsArr[f] = rms
            framePeakArr[f] = lPeak
            if (rms > maxFrameRms) maxFrameRms = rms
            if (rms > 1.5e-4f) physRmsBuf[physRmsCount++] = rms
        }
        val noiseFloor = if (physRmsCount > 0) {
            java.util.Arrays.sort(physRmsBuf, 0, physRmsCount)
            val takeN = (physRmsCount * 0.15).toInt().coerceAtLeast(1)
            var sum = 0.0
            for (i in 0 until takeN) sum += physRmsBuf[i]
            (sum / takeN).toFloat()
        } else {
            0f
        }
        val minVoicedRms = maxOf(noiseFloor * 1.8f, maxFrameRms * 0.025f, 0.0012f)

        // Boersma (1993) canonical parameters
        val voicingThresh = 0.45
        val silenceThresh = 0.03
        val octaveCost = 0.01
        val octaveJumpCost = 0.35
        val voicedUnvoicedCost = 0.14
        val maxDspCands = 6
        val invLn2 = 1.0 / ln(2.0)

        val candFreq = DoubleArray(totalFrames * candStride)
        val candStr = DoubleArray(totalFrames * candStride) { -1e9 }
        val candRawR = DoubleArray(totalFrames * candStride)
        val candSubharm = DoubleArray(totalFrames * candStride) { -1.0 }
        val candLag = IntArray(totalFrames * candStride)
        val candCnt = IntArray(totalFrames) { 1 }
        val frameZcrHz = FloatArray(totalFrames) { -1f }
        val frameRawBestAcf = FloatArray(totalFrames)

        val rx = DoubleArray(maxLag + 2)
        val topStr = DoubleArray(maxDspCands)
        val topFreq = DoubleArray(maxDspCands)
        val topRawR = DoubleArray(maxDspCands)
        val topLag = IntArray(maxDspCands)

        for (f in 0 until totalFrames) {
            if ((f and 63) == 0 && Thread.currentThread().isInterrupted) break
            val baseIdx = f * candStride
            val silBonus = max(0.0, 2.0 - (framePeakArr[f] / globalPeak) / (silenceThresh / (1.0 + voicingThresh)))
            candFreq[baseIdx] = 0.0
            candStr[baseIdx] = voicingThresh + silBonus

            if (frameRmsArr[f] < minVoicedRms) continue

            val off = f * hopSize
            val fMean = frameMeanArr[f]

            // Sample-rate-invariant ZCR in Hz to reject voiceless fricatives (/s, sh, x, f/)
            var zcr = 0
            var prevSign = (pcm[off] - fMean) >= 0.0
            for (i in 1 until frameSize) {
                val currSign = (pcm[off + i] - fMean) >= 0.0
                if (currSign != prevSign) zcr++
                prevSign = currSign
            }
            val zcrHz = zcr.toDouble() * sr / (2.0 * frameSize)
            frameZcrHz[f] = zcrHz.toFloat()
            if (zcrHz > 5400.0) continue

            for (i in 0 until frameSize) {
                fftRe[i] = (pcm[off + i] - fMean) * hann[i]
                fftIm[i] = 0.0
            }
            for (i in frameSize until nfft) {
                fftRe[i] = 0.0
                fftIm[i] = 0.0
            }
            fftRadix2InPlace(fftRe, fftIm, nfft, inverse = false)
            for (i in 0 until nfft) {
                fftRe[i] = fftRe[i] * fftRe[i] + fftIm[i] * fftIm[i]
                fftIm[i] = 0.0
            }
            fftRadix2InPlace(fftRe, fftIm, nfft, inverse = true)
            val r0 = fftRe[0]
            if (r0 <= 1e-12) continue

            for (lag in 0..maxLag + 1) {
                rx[lag] = if (rw[lag] > 0.15) {
                    ((fftRe[lag] / r0) / rw[lag]).coerceIn(-1.0, 1.0)
                } else {
                    0.0
                }
            }

            var foundCount = 0
            var bestPhysicalR = 0.0
            val startLag = minLag.coerceAtLeast(2)
            for (lag in startLag until maxLag) {
                val c = rx[lag]
                if (c > bestPhysicalR) bestPhysicalR = c
                if (c > 0.30 && c >= rx[lag - 1] && c >= rx[lag + 1]) {
                    val y1 = rx[lag - 1]
                    val y2 = c
                    val y3 = rx[lag + 1]
                    val den = 2.0 * (2.0 * y2 - y1 - y3)
                    val delta = if (abs(den) > 1e-9) ((y1 - y3) / den).coerceIn(-0.5, 0.5) else 0.0
                    val f0 = sr / (lag + delta)
                    if (f0 in searchMinHz.toDouble()..searchMaxHz.toDouble()) {
                        val rInterp = (y2 - 0.25 * (y1 - y3) * delta).coerceAtMost(1.0)
                        val strength = rInterp - octaveCost * ln(searchMaxHz / f0) * invLn2

                        // Insert into sorted top-(maxDspCands-1) buffer
                        val maxVoiced = maxDspCands - 1
                        var pos = foundCount
                        if (foundCount < maxVoiced) {
                            foundCount++
                        } else if (strength <= topStr[maxVoiced - 1]) {
                            continue
                        } else {
                            pos = maxVoiced - 1
                        }
                        while (pos > 0 && strength > topStr[pos - 1]) {
                            topStr[pos] = topStr[pos - 1]
                            topFreq[pos] = topFreq[pos - 1]
                            topRawR[pos] = topRawR[pos - 1]
                            topLag[pos] = topLag[pos - 1]
                            pos--
                        }
                        topStr[pos] = strength
                        topFreq[pos] = f0
                        topRawR[pos] = rInterp
                        topLag[pos] = lag
                    }
                }
            }
            frameRawBestAcf[f] = bestPhysicalR.toFloat().coerceIn(0f, 1f)

            for (k in 0 until foundCount) {
                candStr[baseIdx + k + 1] = topStr[k]
                candFreq[baseIdx + k + 1] = topFreq[k]
                candRawR[baseIdx + k + 1] = topRawR[k]
                candLag[baseIdx + k + 1] = topLag[k]
            }
            candCnt[f] = 1 + foundCount
        }

        // Viterbi Dynamic Programming for globally smooth, octave-consistent pitch track
        val path = runBoersmaViterbiDp(
            totalFrames = totalFrames,
            candStride = candStride,
            candFreq = candFreq,
            candStr = candStr,
            candCnt = candCnt,
            hopSize = hopSize,
            sampleRate = sr,
            octaveJumpCost = octaveJumpCost,
            voicedUnvoicedCost = voicedUnvoicedCost
        )

        val framePitchHz = FloatArray(totalFrames)
        val frameMaxAcf = FloatArray(totalFrames)
        val frameConfidence = FloatArray(totalFrames)
        val framePitchSource = ByteArray(totalFrames)
        val frameSubharmonicRatio = FloatArray(totalFrames)
        val frameIsVoicedSeq = BooleanArray(totalFrames)
        var maxVoicedFrameRms = 0.001f

        for (f in 0 until totalFrames) {
            val k = path[f]
            val idx = f * candStride + k
            if (k > 0 && candFreq[idx] > 0.0) {
                framePitchHz[f] = candFreq[idx].toFloat()
                val rawR = candRawR[idx].toFloat()
                frameMaxAcf[f] = rawR
                frameConfidence[f] = rawR
                framePitchSource[f] = PITCH_SRC_DSP
                if (computeSubharmonicRatio) {
                    val sub = computeWideWindowSubharmonicRatio(
                        pcm = pcm,
                        frameCenter = f * hopSize + frameSize / 2,
                        lag = candLag[idx],
                        sampleRate = sr
                    )
                    candSubharm[idx] = sub
                    frameSubharmonicRatio[f] = sub.toFloat()
                }
                frameIsVoicedSeq[f] = true
                if (frameRmsArr[f] > maxVoicedFrameRms) maxVoicedFrameRms = frameRmsArr[f]
            } else {
                framePitchSource[f] = PITCH_SRC_UV
            }
        }

        // Gentle isolated 1-frame spike cleanup (never doubles genuine multi-frame low tones)
        for (f in 1 until totalFrames - 1) {
            if (frameIsVoicedSeq[f] && frameIsVoicedSeq[f - 1] && frameIsVoicedSeq[f + 1]) {
                val pPrev = framePitchHz[f - 1].toDouble()
                val pCurr = framePitchHz[f].toDouble()
                val pNext = framePitchHz[f + 1].toDouble()
                val nbrMid = 0.5 * (pPrev + pNext)
                if (abs(ln(pPrev / pNext) * invLn2) < 0.25 && abs(ln(pCurr / nbrMid) * invLn2) > 0.45) {
                    framePitchHz[f] = nbrMid.toFloat()
                }
            }
        }

        val voicedPitchList = ArrayList<Float>(totalFrames)
        for (f in 0 until totalFrames) {
            if (frameIsVoicedSeq[f] && framePitchHz[f] > 0f) {
                voicedPitchList.add(framePitchHz[f])
            }
        }

        return BoersmaPitchTrack(
            hopSize = hopSize,
            frameSize = frameSize,
            totalFrames = totalFrames,
            sampleRate = sr,
            searchMinHz = searchMinHz,
            searchMaxHz = searchMaxHz,
            noiseFloor = noiseFloor,
            maxFrameRms = maxFrameRms,
            framePitchHz = framePitchHz,
            frameMaxAcf = frameMaxAcf,
            frameRawBestAcf = frameRawBestAcf,
            frameConfidence = frameConfidence,
            framePitchSource = framePitchSource,
            frameRmsArr = frameRmsArr,
            frameSubharmonicRatio = frameSubharmonicRatio,
            frameZcrHz = frameZcrHz,
            frameIsVoicedSeq = frameIsVoicedSeq,
            maxVoicedFrameRms = maxVoicedFrameRms,
            voicedPitchList = voicedPitchList,
            candStride = candStride,
            candFreq = candFreq,
            candStr = candStr,
            candRawR = candRawR,
            candSubharm = candSubharm,
            candLag = candLag,
            candCnt = candCnt
        )
    }

    private fun computeFrameLowBandRatio(
        pcm: FloatArray,
        off: Int,
        frameSize: Int,
        sampleRate: Int
    ): Float {
        if (off < 0 || off >= pcm.size) return 0f
        val end = (off + frameSize).coerceAtMost(pcm.size)
        val len = end - off
        if (len <= 1) return 0f
        val lpAlpha = exp(-2.0 * PI * 900.0 / sampleRate.coerceAtLeast(8000)).toFloat()
        val oneMinus = 1.0f - lpAlpha
        var sumSq = 0.0
        var lpSumSq = 0.0
        var lpState = pcm[off]
        for (k in off until end) {
            val v = pcm[k]
            sumSq += v * v
            lpState = oneMinus * v + lpAlpha * lpState
            lpSumSq += lpState * lpState
        }
        val rms = sqrt(sumSq / len).toFloat()
        val lpRms = sqrt(lpSumSq / len).toFloat()
        return if (rms > 1e-6f) (lpRms / rms).coerceIn(0f, 1.2f) else 0f
    }

    private fun computeFrameZcrHz(
        pcm: FloatArray,
        off: Int,
        frameSize: Int,
        sampleRate: Int
    ): Float {
        if (off < 0 || off >= pcm.size) return 0f
        val end = (off + frameSize).coerceAtMost(pcm.size)
        val len = end - off
        if (len <= 1) return 0f
        var meanSum = 0.0
        for (i in off until end) meanSum += pcm[i]
        val fMean = meanSum / len
        var zcr = 0
        var prevSign = (pcm[off] - fMean) >= 0.0
        for (i in off + 1 until end) {
            val currSign = (pcm[i] - fMean) >= 0.0
            if (currSign != prevSign) zcr++
            prevSign = currSign
        }
        return (zcr.toDouble() * sampleRate.coerceAtLeast(8000) / (2.0 * len)).toFloat()
    }

    /**
     * Two-stage fast-path gating (<0.05 ms on clean recordings) determining whether
     * SwiftF0 neural pitch fallback should be invoked:
     * - Trigger A (High Noise): `snrDb < 16.0f`
     * - Trigger B (Creak / Low-Freq Dropout): >=3 consecutive low-band sonorant unvoiced frames
     *   OR >=10% voiced frames with weak ACF (0.30..0.55) / strong subharmonics (>0.90)
     * - Trigger C (Octave Jump / Full-Segment Miss): `!isValidVoiced` (with >=80 ms low-band sonorant)
     *   OR adjacent voiced octave jumps (>0.45 oct) >= 2 frames or >= 5% of voiced transitions.
     */
    internal fun evaluateSwiftF0Triggers(
        pcm: FloatArray,
        sampleRate: Int,
        rawTrack: BoersmaPitchTrack,
        snrDb: Float,
        speechStartSample: Int,
        speechEndSample: Int
    ): NeuralF0TriggerDecision {
        val totalFrames = rawTrack.totalFrames
        if (totalFrames <= 0) return NeuralF0TriggerDecision.NONE

        val triggerA = snrDb < 16.0f
        val maxFrameIdx = totalFrames - 1
        val startF = ((speechStartSample - rawTrack.frameSize * 0.5) / rawTrack.hopSize)
            .roundToInt().coerceIn(0, maxFrameIdx)
        val endF = ((speechEndSample - rawTrack.frameSize * 0.5) / rawTrack.hopSize)
            .roundToInt().coerceIn(startF, maxFrameIdx)

        val invLn2 = 1.0 / ln(2.0)
        val creakRmsFloor = rawTrack.maxFrameRms * 0.14f
        val sonorantFloor = maxOf(rawTrack.noiseFloor * 1.4f, creakRmsFloor, 0.002f)

        var curDropoutRun = 0
        var maxDropoutRun = 0
        var voicedActive = 0
        var weakOrSubharm = 0
        var adjVoicedPairs = 0
        var octaveJumps = 0
        var lowBandSonorantFrames = 0

        for (f in startF..endF) {
            val isVoiced = rawTrack.frameIsVoicedSeq[f] && rawTrack.framePitchHz[f] > 0f
            if (isVoiced) {
                curDropoutRun = 0
                voicedActive++
                val acf = rawTrack.frameMaxAcf[f]
                val sub = rawTrack.frameSubharmonicRatio[f]
                // On a clean periodic vowel, rx[2*lag]/rx[lag] is ~1.00 with strong acf >= 0.85;
                // true diplophonic subharmonics have rx[2*lag] > rx[lag] (sub > 1.04) or degraded acf < 0.72.
                if ((acf in 0.30f..0.55f) || sub > 1.04f || (acf < 0.72f && sub > 0.90f)) {
                    weakOrSubharm++
                }
                if (f > startF && rawTrack.frameIsVoicedSeq[f - 1] && rawTrack.framePitchHz[f - 1] > 0f) {
                    adjVoicedPairs++
                    val octDelta = abs(ln(rawTrack.framePitchHz[f].toDouble() / rawTrack.framePitchHz[f - 1].toDouble()) * invLn2)
                    if (octDelta > 0.45) {
                        octaveJumps++
                    }
                }
            } else {
                val rms = rawTrack.frameRmsArr[f]
                if (rms >= creakRmsFloor && rms > 0.001f) {
                    val off = f * rawTrack.hopSize
                    val zcrHz = rawTrack.frameZcrHz[f].let {
                        if (it >= 0f) it else computeFrameZcrHz(pcm, off, rawTrack.frameSize, sampleRate)
                    }
                    if (zcrHz <= 2400f) {
                        val lowRatio = computeFrameLowBandRatio(pcm, off, rawTrack.frameSize, sampleRate)
                        if (zcrHz <= 2200f && lowRatio >= 0.58f) {
                            curDropoutRun++
                            if (curDropoutRun > maxDropoutRun) maxDropoutRun = curDropoutRun
                        } else {
                            curDropoutRun = 0
                        }
                        if (rms >= sonorantFloor && lowRatio >= 0.55f) {
                            lowBandSonorantFrames++
                        }
                    } else {
                        curDropoutRun = 0
                    }
                } else {
                    curDropoutRun = 0
                }
            }
        }

        val weakRatio = if (voicedActive > 0) weakOrSubharm.toFloat() / voicedActive.toFloat() else 0f
        val triggerB = maxDropoutRun >= 3 || (voicedActive > 0 && weakRatio >= 0.10f)

        val isRawValidVoiced = rawTrack.voicedPitchList.size >= 3
        val fullMissSonorant = !isRawValidVoiced && (lowBandSonorantFrames + voicedActive) >= 8
        val jumpRatio = if (adjVoicedPairs > 0) octaveJumps.toFloat() / adjVoicedPairs.toFloat() else 0f
        val triggerC = fullMissSonorant || octaveJumps >= 2 || (adjVoicedPairs > 0 && jumpRatio >= 0.05f)

        return NeuralF0TriggerDecision(
            triggerAHighNoise = triggerA,
            triggerBCreakOrWeakAcf = triggerB,
            triggerCOctaveJumpOrMiss = triggerC,
            maxCreakyDropoutRun = maxDropoutRun,
            weakOrSubharmRatio = weakRatio,
            octaveJumpCount = octaveJumps
        )
    }

    /**
     * Runs SwiftF0 over the cropped active region `[speechStart - 64ms, speechEnd + 64ms]`,
     * sliding in <= 15.0s windows on very long recordings to bound peak memory.
     */
    private fun estimateSwiftF0Track(
        pcm: FloatArray,
        sampleRate: Int,
        speechStartSample: Int,
        speechEndSample: Int
    ): NeuralPitchTrack? {
        if (pcm.isEmpty() || sampleRate < 4000) return null
        val padSamples = (sampleRate * 0.064).roundToInt().coerceAtLeast(0)
        val cropStart = (speechStartSample - padSamples).coerceAtLeast(0)
        val cropEnd = (speechEndSample + padSamples).coerceAtMost(pcm.size)
        if (cropEnd - cropStart < 256) return null

        fun invokeChunk(chunkStart: Int, chunkEnd: Int): NeuralPitchTrack? {
            val slice = if (chunkStart == 0 && chunkEnd == pcm.size) pcm else pcm.copyOfRange(chunkStart, chunkEnd)
            val startOffsetSec = chunkStart.toDouble() / sampleRate.toDouble()
            val override = testSwiftF0Provider
            val track = if (override != null) {
                runCatching { override.invoke(slice, sampleRate, startOffsetSec) }.getOrNull()
            } else {
                runCatching {
                    AcousticAlignPlatformBridge.estimatePitchSwiftF0(
                        samples = slice,
                        sampleRate = sampleRate,
                        startOffsetSec = startOffsetSec
                    )
                }.getOrNull()
            } ?: return null
            if (track.f0Hz.isEmpty() || track.confidence.size != track.f0Hz.size) return null
            if (!track.hopSec.isFinite() || track.hopSec <= 0.0 || !track.startOffsetSec.isFinite()) return null
            return track
        }

        val spanSec = (cropEnd - cropStart).toDouble() / sampleRate.toDouble()
        if (spanSec <= MAX_NEURAL_F0_SPAN_SEC) {
            return invokeChunk(cropStart, cropEnd)
        }

        val maxChunkSamples = (MAX_NEURAL_F0_SPAN_SEC * sampleRate).roundToInt().coerceAtLeast(sampleRate)
        data class ChunkSlice(
            val track: NeuralPitchTrack,
            val coreStartSec: Double,
            val coreEndSec: Double,
            val isFirstChunk: Boolean,
            val isLastChunk: Boolean
        )
        val chunks = ArrayList<ChunkSlice>()

        var cursor = cropStart
        while (cursor < cropEnd) {
            val coreEnd = (cursor + maxChunkSamples).coerceAtMost(cropEnd)
            val winStart = (cursor - padSamples).coerceAtLeast(cropStart)
            val winEnd = (coreEnd + padSamples).coerceAtMost(cropEnd)
            val chunk = invokeChunk(winStart, winEnd)
            if (chunk != null) {
                chunks.add(
                    ChunkSlice(
                        track = chunk,
                        coreStartSec = cursor.toDouble() / sampleRate.toDouble(),
                        coreEndSec = coreEnd.toDouble() / sampleRate.toDouble(),
                        isFirstChunk = (cursor == cropStart),
                        isLastChunk = (coreEnd == cropEnd)
                    )
                )
            }
            cursor = coreEnd
        }

        if (chunks.isEmpty()) return null

        val hopSec = chunks.first().track.hopSec
        val modelTag = chunks.first().track.modelTag
        val originSec = cropStart.toDouble() / sampleRate.toDouble()
        val totalGridFrames = (ceil(spanSec / hopSec).toInt() + 1).coerceAtLeast(1)
        val mergedF0 = FloatArray(totalGridFrames)
        val mergedConf = FloatArray(totalGridFrames)
        val bestDist = DoubleArray(totalGridFrames) { Double.POSITIVE_INFINITY }

        for (slice in chunks) {
            val chunk = slice.track
            for (k in chunk.f0Hz.indices) {
                val t = chunk.startOffsetSec + k * chunk.hopSec
                val inCore = (slice.isFirstChunk || t >= slice.coreStartSec) &&
                    (slice.isLastChunk || t < slice.coreEndSec)
                if (inCore) {
                    val exactIdx = (t - originSec) / hopSec
                    val idx = exactIdx.roundToInt()
                    if (idx in 0 until totalGridFrames) {
                        val dist = abs(exactIdx - idx)
                        if (dist < bestDist[idx]) {
                            bestDist[idx] = dist
                            mergedF0[idx] = chunk.f0Hz[k]
                            mergedConf[idx] = chunk.confidence[k]
                        }
                    }
                }
            }
        }

        return NeuralPitchTrack(
            hopSec = hopSec,
            startOffsetSec = originSec,
            f0Hz = mergedF0,
            confidence = mergedConf,
            modelTag = modelTag
        )
    }

    /**
     * Computes period-doubling subharmonic ratio `r_rect(2*lag) / r_rect(lag)` using de-meaned
     * rectangular-window Pearson autocorrelation over a dedicated ~60 ms span centered on [frameCenter].
     * Avoids Hann-window `rw[lag] > 0.15` truncation (~0.52*N / 96 Hz) so low-F0 creak and diplophonic
     * subharmonics down to ~55 Hz remain visible.
     */
    internal fun computeWideWindowSubharmonicRatio(
        pcm: FloatArray,
        frameCenter: Int,
        lag: Int,
        sampleRate: Int
    ): Double {
        if (lag <= 0) return 0.0
        val doubleLag = lag * 2
        val targetCorrLen = maxOf((sampleRate * 0.024).roundToInt(), lag)
        val maxCorrLen = pcm.size - doubleLag
        val corrLen = minOf(targetCorrLen, maxCorrLen)
        val minCorrLen = minOf(lag, (sampleRate * 0.008).roundToInt().coerceAtLeast(16))
        if (corrLen < minCorrLen) return 0.0

        fun rectNormAcf(l: Int): Double {
            val span = corrLen + l
            val s0 = (frameCenter - span / 2).coerceIn(0, (pcm.size - span).coerceAtLeast(0))
            val s1 = s0 + l
            var sumA = 0.0
            var sumB = 0.0
            for (i in 0 until corrLen) {
                sumA += pcm[s0 + i]
                sumB += pcm[s1 + i]
            }
            val meanA = sumA / corrLen
            val meanB = sumB / corrLen
            var num = 0.0
            var denA = 0.0
            var denB = 0.0
            for (i in 0 until corrLen) {
                val a = pcm[s0 + i] - meanA
                val b = pcm[s1 + i] - meanB
                num += a * b
                denA += a * a
                denB += b * b
            }
            val den = sqrt(denA * denB)
            return if (den > 1e-12) (num / den).coerceIn(-1.0, 1.0) else 0.0
        }

        val r1 = rectNormAcf(lag)
        if (r1 <= 0.15) return 0.0
        val r2 = rectNormAcf(doubleLag)
        return if (r2 > 0.0) (r2 / r1).coerceIn(0.0, 1.5) else 0.0
    }

    /**
     * Maps SwiftF0 (16 ms hop / 62.5 Hz) onto Boersma's 10 ms (100 Hz) frame centers using
     * jump-safe log2-domain interpolation: only interpolates frequency when BOTH flanking frames
     * have confidence >= 0.65 and |log2(f_k / f_{k+1})| < 0.35 octaves.
     */
    internal fun alignNeuralPitchTrackToBoersmaGrid(
        neuralTrack: NeuralPitchTrack,
        totalFrames: Int,
        hopSize: Int,
        frameSize: Int,
        sampleRate: Int
    ): AlignedNeuralPitchGrid {
        val alignedF0 = FloatArray(totalFrames)
        val alignedConf = FloatArray(totalFrames)
        val n = neuralTrack.f0Hz.size
        if (totalFrames <= 0 || n <= 0 || neuralTrack.confidence.size != n || neuralTrack.hopSec <= 0.0) {
            return AlignedNeuralPitchGrid(alignedF0, alignedConf)
        }
        val sr = sampleRate.coerceAtLeast(8000).toDouble()
        val invLn2 = 1.0 / ln(2.0)

        for (f in 0 until totalFrames) {
            val tCenter = (f * hopSize + frameSize * 0.5) / sr
            val pos = (tCenter - neuralTrack.startOffsetSec) / neuralTrack.hopSec
            if (!pos.isFinite() || pos < -0.5 || pos > (n - 1) + 0.5) continue

            val k0 = floor(pos).toInt().coerceIn(0, n - 1)
            val k1 = (k0 + 1).coerceAtMost(n - 1)
            val alpha = (pos - k0).coerceIn(0.0, 1.0)

            val c0 = neuralTrack.confidence[k0].takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
            val c1 = neuralTrack.confidence[k1].takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
            val f0 = neuralTrack.f0Hz[k0].takeIf { it.isFinite() && it > 0f } ?: 0f
            val f1 = neuralTrack.f0Hz[k1].takeIf { it.isFinite() && it > 0f } ?: 0f

            alignedConf[f] = ((1.0 - alpha) * c0 + alpha * c1).toFloat().coerceIn(0f, 1f)

            if (k0 == k1) {
                alignedF0[f] = f0
            } else if (c0 >= 0.65f && c1 >= 0.65f && f0 > 0f && f1 > 0f &&
                abs(ln(f0.toDouble() / f1.toDouble()) * invLn2) < 0.35
            ) {
                alignedF0[f] = exp((1.0 - alpha) * ln(f0.toDouble()) + alpha * ln(f1.toDouble())).toFloat()
            } else {
                val pickK = when {
                    c0 > c1 + 1e-4f -> k0
                    c1 > c0 + 1e-4f -> k1
                    alpha <= 0.5 -> k0
                    else -> k1
                }
                val chosen = neuralTrack.f0Hz[pickK]
                alignedF0[f] = if (chosen.isFinite() && chosen > 0f) chosen else 0f
            }
        }
        return AlignedNeuralPitchGrid(alignedF0, alignedConf)
    }

    /**
     * Candidate-injection + second-pass joint Viterbi fusion combining raw Boersma candidates,
     * optional SwiftF0 neural pitch track, and optional in-memory auxiliary-denoised Boersma track.
     *
     * Key guarantees:
     * - Zero FFT recomputation on raw PCM (reuses preserved candidate pool).
     * - Rule 1 consensus boost (±1 semitone) preserves Boersma sub-sample accuracy while lifting true octave.
     * - Rule 2 fallback injection allows creaky / low-falling F0 down to 46.875 Hz.
     * - Rule 3 dual-low / voiceless-fricative / low-energy silence guard prevents hallucinations.
     * - Cross-source (DSP<->NN) 2-frame log-domain [0.25, 0.50, 0.25] transition smoothing.
     * - Physical raw `frameMaxAcf` and `frameSubharmonicRatio` are NEVER overwritten by neural/denoised values.
     */
    internal fun fusePitchTracksWithJointViterbi(
        rawPcm: FloatArray,
        sampleRate: Int,
        rawTrack: BoersmaPitchTrack,
        snrDb: Float,
        neuralTrack: NeuralPitchTrack?,
        auxDenoisedTrack: BoersmaPitchTrack? = null,
        vadPosteriors: NeuralVadPosteriors? = null
    ): BoersmaPitchTrack {
        val totalFrames = rawTrack.totalFrames
        if (totalFrames <= 0 || (neuralTrack == null && auxDenoisedTrack == null)) return rawTrack

        val candStride = rawTrack.candStride
        val candFreq = rawTrack.candFreq.copyOf()
        val candStr = rawTrack.candStr.copyOf()
        val candRawR = rawTrack.candRawR.copyOf()
        val candSubharm = rawTrack.candSubharm.copyOf()
        val candLag = rawTrack.candLag.copyOf()
        val candCnt = rawTrack.candCnt.copyOf()
        val candSource = ByteArray(totalFrames * candStride) { PITCH_SRC_UV }
        val candConf = FloatArray(totalFrames * candStride)
        val candFromAux = BooleanArray(totalFrames * candStride)

        for (f in 0 until totalFrames) {
            val base = f * candStride
            for (k in 1 until candCnt[f]) {
                candSource[base + k] = PITCH_SRC_DSP
                candConf[base + k] = candRawR[base + k].toFloat()
            }
        }

        val alignedNeural = neuralTrack?.let {
            alignNeuralPitchTrackToBoersmaGrid(
                neuralTrack = it,
                totalFrames = totalFrames,
                hopSize = rawTrack.hopSize,
                frameSize = rawTrack.frameSize,
                sampleRate = sampleRate
            )
        }

        // Cross-verify auxiliary denoised Boersma track against raw Boersma on overlapping voiced frames
        // to reject abnormal octave drift (>20% median divergence) when SwiftF0 is not available to arbitrate.
        val usableAuxTrack = if (auxDenoisedTrack != null && auxDenoisedTrack.totalFrames > 0) {
            val overlapDiffs = ArrayList<Float>()
            val commonLen = minOf(totalFrames, auxDenoisedTrack.totalFrames)
            for (f in 0 until commonLen) {
                if (rawTrack.frameIsVoicedSeq[f] && auxDenoisedTrack.frameIsVoicedSeq[f] &&
                    rawTrack.framePitchHz[f] > 0f && auxDenoisedTrack.framePitchHz[f] > 0f
                ) {
                    val rawF = rawTrack.framePitchHz[f]
                    val auxF = auxDenoisedTrack.framePitchHz[f]
                    overlapDiffs.add(abs(auxF - rawF) / rawF)
                }
            }
            val rejectAux = if (overlapDiffs.size >= 5) {
                overlapDiffs.sort()
                val medRelDiff = overlapDiffs[overlapDiffs.size / 2]
                medRelDiff > 0.20f &&
                    alignedNeural == null &&
                    rawTrack.voicedPitchList.size >= 8 &&
                    rawTrack.voicedPitchList.size >= (auxDenoisedTrack.voicedPitchList.size * 0.75f).toInt()
            } else {
                false
            }
            if (rejectAux) null else auxDenoisedTrack
        } else {
            null
        }

        val voicingThresh = 0.45
        val invLn2 = 1.0 / ln(2.0)
        val srD = sampleRate.coerceAtLeast(8000).toDouble()
        val maxSearchHz = rawTrack.searchMaxHz.toDouble().coerceAtLeast(340.0)
        val creakRmsFloor = rawTrack.maxFrameRms * 0.14f

        fun appendOrReplaceWeakest(
            base: Int,
            f: Int,
            freq: Double,
            str: Double,
            rawR: Double,
            sub: Double,
            src: Byte,
            conf: Float,
            fromAux: Boolean
        ) {
            val cnt = candCnt[f]
            val slot = if (cnt < candStride) {
                candCnt[f] = cnt + 1
                cnt
            } else {
                var worstK = 1
                for (k in 2 until cnt) {
                    if (candStr[base + k] < candStr[base + worstK]) worstK = k
                }
                if (str <= candStr[base + worstK]) return
                worstK
            }
            candFreq[base + slot] = freq
            candStr[base + slot] = str
            candRawR[base + slot] = rawR
            candSubharm[base + slot] = sub
            candLag[base + slot] = 0
            candSource[base + slot] = src
            candConf[base + slot] = conf
            candFromAux[base + slot] = fromAux
        }

        for (f in 0 until totalFrames) {
            val base = f * candStride
            val off = f * rawTrack.hopSize
            val tCenter = (off + rawTrack.frameSize * 0.5) / srD

            val snrQ = ((snrDb - 12f) / 6f).coerceIn(0f, 1f)
            val acfQ = if (rawTrack.frameIsVoicedSeq[f]) {
                ((rawTrack.frameMaxAcf[f] - 0.50f) / 0.22f).coerceIn(0f, 1f)
            } else {
                0f
            }
            val subRatio = rawTrack.frameSubharmonicRatio[f]
            val acfVal = rawTrack.frameMaxAcf[f]
            // Clean periodic vowels have rx[2T]/rx[T] ~ 1.00 with strong ACF; only penalize genuine
            // period-doubling subharmonics (sub > 1.02) or degraded ACF paired with strong double-period peak.
            val subQ = when {
                subRatio >= 1.08f -> 0f
                subRatio > 1.02f -> ((1.08f - subRatio) / 0.06f).coerceIn(0f, 1f)
                acfVal < 0.72f && subRatio > 0.92f -> ((1.00f - subRatio) / 0.08f).coerceIn(0f, 1f)
                else -> 1f
            }
            val qDsp = (snrQ * acfQ * subQ).toDouble().coerceIn(0.0, 1.0)

            val zcrHz = rawTrack.frameZcrHz[f].let {
                if (it >= 0f) it else computeFrameZcrHz(rawPcm, off, rawTrack.frameSize, sampleRate)
            }
            val rms = rawTrack.frameRmsArr[f]

            val fNn = alignedNeural?.f0Hz?.get(f) ?: 0f
            val cNn = alignedNeural?.confidence?.get(f) ?: 0f

            // Rule 3: Strict voiceless / fricative / silence guard (anti-hallucination)
            val vadLow = vadPosteriors == null || vadPosteriors.sampleVadAt(tCenter) < 0.25f
            val isNearDigitalSilence = rms < 0.0008f
            val isLowEnergyNoise = rms < rawTrack.noiseFloor * 1.35f && vadLow
            val forbidNeuralInjection = isNearDigitalSilence ||
                cNn < 0.68f ||
                (zcrHz > 5400f && cNn < 0.90f) ||
                isLowEnergyNoise
            val forbidAuxInjection = isNearDigitalSilence ||
                zcrHz > 5400f ||
                (rms < rawTrack.noiseFloor * 1.15f && cNn < 0.72f)

            // High-noise auxiliary denoised Boersma candidate integration
            if (usableAuxTrack != null && !forbidAuxInjection && f < usableAuxTrack.totalFrames &&
                usableAuxTrack.frameIsVoicedSeq[f]
            ) {
                val auxF0 = usableAuxTrack.framePitchHz[f].toDouble()
                val auxAcf = usableAuxTrack.frameMaxAcf[f].toDouble().coerceIn(0.0, 1.0)
                if (auxF0 in 46.875..maxSearchHz && auxAcf >= 0.45) {
                    var matchedAux = false
                    val curCnt = candCnt[f]
                    for (k in 1 until curCnt) {
                        val fk = candFreq[base + k]
                        if (fk > 0.0 && abs(ln(fk / auxF0) * invLn2) <= 0.08) {
                            matchedAux = true
                            candStr[base + k] += 0.16 * (1.0 - 0.6 * qDsp) * auxAcf
                            candConf[base + k] = maxOf(candConf[base + k], auxAcf.toFloat().coerceIn(0.45f, 0.95f))
                            if (!rawTrack.frameIsVoicedSeq[f] || rawTrack.frameMaxAcf[f] < 0.50f) {
                                candFromAux[base + k] = true
                            }
                        }
                    }
                    if (!matchedAux) {
                        val auxStr = voicingThresh + 0.44 * ((auxAcf - 0.45) / 0.55).coerceIn(0.0, 1.0) * (1.0 - 0.45 * qDsp)
                        appendOrReplaceWeakest(
                            base = base,
                            f = f,
                            freq = auxF0,
                            str = auxStr,
                            rawR = rawTrack.frameRawBestAcf[f].toDouble(),
                            sub = rawTrack.frameSubharmonicRatio[f].toDouble(),
                            src = PITCH_SRC_DSP,
                            conf = auxAcf.toFloat().coerceIn(0.45f, 0.95f),
                            fromAux = true
                        )
                    }
                    if (snrDb < 14f && auxAcf >= 0.52) {
                        candStr[base] = minOf(candStr[base], voicingThresh + 0.15)
                    }
                }
            }

            // Rule 1: SwiftF0 Consensus Boost (±1 semitone => |log2(fk/f_nn)| <= 0.08)
            var hasConsensus = false
            if (alignedNeural != null && fNn in 46.875f..maxSearchHz.toFloat() && cNn >= 0.72f) {
                val curCnt = candCnt[f]
                for (k in 1 until curCnt) {
                    val fk = candFreq[base + k]
                    if (fk > 0.0 && abs(ln(fk / fNn.toDouble()) * invLn2) <= 0.08) {
                        hasConsensus = true
                        candStr[base + k] += 0.22 * (1.0 - 0.6 * qDsp) * cNn.toDouble()
                        candSource[base + k] = PITCH_SRC_DSP_NN
                        candConf[base + k] = maxOf(candConf[base + k], (0.45f + 0.50f * cNn).coerceIn(0.45f, 0.95f))
                    }
                }
            }

            // Rule 2: SwiftF0 Neural Fallback Candidate Injection (down to 46.875 Hz for creak / low tones)
            if (alignedNeural != null && !forbidNeuralInjection && !hasConsensus &&
                fNn in 46.875f..maxSearchHz.toFloat()
            ) {
                val isCreakySonorant = !rawTrack.frameIsVoicedSeq[f] &&
                    rms >= creakRmsFloor &&
                    zcrHz <= 2200f &&
                    computeFrameLowBandRatio(rawPcm, off, rawTrack.frameSize, sampleRate) >= 0.58f
                val tauInj = if (snrDb < 10f || isCreakySonorant) 0.72 else 0.80
                if (cNn.toDouble() >= tauInj) {
                    val beta = if (snrDb < 10f) 0.52 else 0.42
                    val sNn = voicingThresh + beta * ((cNn.toDouble() - tauInj) / (1.0 - tauInj)).coerceIn(0.0, 1.0) *
                        (1.0 - 0.5 * qDsp)
                    if (snrDb < 10f || isCreakySonorant) {
                        candStr[base] = minOf(candStr[base], voicingThresh + 0.12)
                    }
                    appendOrReplaceWeakest(
                        base = base,
                        f = f,
                        freq = fNn.toDouble(),
                        str = sNn,
                        rawR = rawTrack.frameRawBestAcf[f].toDouble(),
                        sub = rawTrack.frameSubharmonicRatio[f].toDouble(),
                        src = PITCH_SRC_NN,
                        conf = (0.45f + 0.50f * cNn).coerceIn(0.45f, 0.95f),
                        fromAux = false
                    )
                }
            }
        }

        // Second-pass Joint Viterbi Decoding over fused candidate pool
        val path = runBoersmaViterbiDp(
            totalFrames = totalFrames,
            candStride = candStride,
            candFreq = candFreq,
            candStr = candStr,
            candCnt = candCnt,
            hopSize = rawTrack.hopSize,
            sampleRate = sampleRate
        )

        val fusedPitchHz = FloatArray(totalFrames)
        // CRITICAL: preserve physical raw-PCM frameMaxAcf & frameSubharmonicRatio (NEVER overwrite with NN/aux!)
        val fusedMaxAcf = rawTrack.frameMaxAcf.copyOf()
        val fusedSubharm = rawTrack.frameSubharmonicRatio.copyOf()
        val fusedConfidence = FloatArray(totalFrames)
        val fusedSource = ByteArray(totalFrames)
        val fusedIsVoiced = BooleanArray(totalFrames)
        var maxVoicedFrameRms = rawTrack.maxVoicedFrameRms.coerceAtLeast(0.001f)
        var auxUsedCount = 0

        for (f in 0 until totalFrames) {
            val k = path[f]
            val idx = f * candStride + k
            if (k > 0 && candFreq[idx] > 0.0) {
                fusedPitchHz[f] = candFreq[idx].toFloat()
                fusedIsVoiced[f] = true
                val src = candSource[idx]
                fusedSource[f] = src
                fusedConfidence[f] = candConf[idx].coerceIn(0f, 1f)
                if (!candFromAux[idx] && (src == PITCH_SRC_DSP || src == PITCH_SRC_DSP_NN)) {
                    // Genuine raw-PCM Boersma candidate selected: keep its exact raw physical ACF/subharm
                    fusedMaxAcf[f] = candRawR[idx].toFloat()
                    val sub = if (candSubharm[idx] >= 0.0) {
                        candSubharm[idx]
                    } else {
                        val computed = computeWideWindowSubharmonicRatio(
                            pcm = rawPcm,
                            frameCenter = f * rawTrack.hopSize + rawTrack.frameSize / 2,
                            lag = candLag[idx],
                            sampleRate = sampleRate
                        )
                        candSubharm[idx] = computed
                        computed
                    }
                    fusedSubharm[f] = sub.toFloat()
                }
                if (candFromAux[idx]) {
                    auxUsedCount++
                }
                if (rawTrack.frameRmsArr[f] > maxVoicedFrameRms) {
                    maxVoicedFrameRms = rawTrack.frameRmsArr[f]
                }
            } else {
                fusedSource[f] = PITCH_SRC_UV
            }
        }

        // Cross-source boundary 2-frame log-domain [0.25, 0.50, 0.25] transition smoothing (DSP <-> NN)
        val isBoundaryFrame = BooleanArray(totalFrames)
        for (f in 1 until totalFrames) {
            if (fusedIsVoiced[f] && fusedIsVoiced[f - 1]) {
                val prevIsNn = fusedSource[f - 1] == PITCH_SRC_NN
                val currIsNn = fusedSource[f] == PITCH_SRC_NN
                if (prevIsNn != currIsNn) {
                    for (d in -1..1) {
                        val b = f + d
                        if (b in 1 until totalFrames - 1) isBoundaryFrame[b] = true
                    }
                    if (f - 2 in 1 until totalFrames - 1) isBoundaryFrame[f - 2] = true
                }
            }
        }
        val preSmoothPitch = fusedPitchHz.copyOf()
        for (f in 1 until totalFrames - 1) {
            if (isBoundaryFrame[f] && fusedIsVoiced[f - 1] && fusedIsVoiced[f] && fusedIsVoiced[f + 1] &&
                preSmoothPitch[f - 1] > 0f && preSmoothPitch[f] > 0f && preSmoothPitch[f + 1] > 0f
            ) {
                val logVal = 0.25 * ln(preSmoothPitch[f - 1].toDouble()) +
                    0.50 * ln(preSmoothPitch[f].toDouble()) +
                    0.25 * ln(preSmoothPitch[f + 1].toDouble())
                fusedPitchHz[f] = exp(logVal).toFloat()
            }
        }

        // Gentle isolated 1-frame spike cleanup
        for (f in 1 until totalFrames - 1) {
            if (fusedIsVoiced[f] && fusedIsVoiced[f - 1] && fusedIsVoiced[f + 1]) {
                val pPrev = fusedPitchHz[f - 1].toDouble()
                val pCurr = fusedPitchHz[f].toDouble()
                val pNext = fusedPitchHz[f + 1].toDouble()
                val nbrMid = 0.5 * (pPrev + pNext)
                if (abs(ln(pPrev / pNext) * invLn2) < 0.25 && abs(ln(pCurr / nbrMid) * invLn2) > 0.45) {
                    fusedPitchHz[f] = nbrMid.toFloat()
                }
            }
        }

        val voicedPitchList = ArrayList<Float>(totalFrames)
        for (f in 0 until totalFrames) {
            if (fusedIsVoiced[f] && fusedPitchHz[f] > 0f) {
                voicedPitchList.add(fusedPitchHz[f])
            }
        }

        return BoersmaPitchTrack(
            hopSize = rawTrack.hopSize,
            frameSize = rawTrack.frameSize,
            totalFrames = totalFrames,
            sampleRate = sampleRate,
            searchMinHz = rawTrack.searchMinHz,
            searchMaxHz = rawTrack.searchMaxHz,
            noiseFloor = rawTrack.noiseFloor,
            maxFrameRms = rawTrack.maxFrameRms,
            framePitchHz = fusedPitchHz,
            frameMaxAcf = fusedMaxAcf,
            frameRawBestAcf = rawTrack.frameRawBestAcf,
            frameConfidence = fusedConfidence,
            framePitchSource = fusedSource,
            frameRmsArr = rawTrack.frameRmsArr,
            frameSubharmonicRatio = fusedSubharm,
            frameZcrHz = rawTrack.frameZcrHz,
            frameIsVoicedSeq = fusedIsVoiced,
            maxVoicedFrameRms = maxVoicedFrameRms,
            voicedPitchList = voicedPitchList,
            candStride = candStride,
            candFreq = candFreq,
            candStr = candStr,
            candRawR = candRawR,
            candSubharm = candSubharm,
            candLag = candLag,
            candCnt = candCnt,
            neuralF0Triggered = alignedNeural != null,
            usedAuxDenoiseForF0 = auxUsedCount > 0
        )
    }

    private fun enhancePitchTrackWithNeuralAndAuxDenoise(
        rawPcm: RawFieldPcm,
        sampleRate: Int,
        normGender: String,
        pitchRange: Pair<Float, Float>?,
        rawTrack: BoersmaPitchTrack,
        snrDb: Float,
        speechStartSample: Int,
        speechEndSample: Int,
        engineMode: AcousticEngineMode,
        rawVadHadSegments: Boolean,
        allowExtremeLowSnrVadFallback: Boolean
    ): PitchEnhancementOutcome {
        if (engineMode != AcousticEngineMode.AUTO || rawTrack.totalFrames <= 0) {
            return PitchEnhancementOutcome(track = rawTrack)
        }

        val shouldTryAuxDenoise = AuxiliaryDenoiser.isAvailable() &&
            (snrDb < 14.0f || (rawTrack.voicedPitchList.size < 3 && snrDb < 18.0f))

        val swiftF0Ready = isSwiftF0Active(engineMode)
        val triggerDecision = if (swiftF0Ready) {
            evaluateSwiftF0Triggers(
                pcm = rawPcm.samples,
                sampleRate = sampleRate,
                rawTrack = rawTrack,
                snrDb = snrDb,
                speechStartSample = speechStartSample,
                speechEndSample = speechEndSample
            )
        } else {
            NeuralF0TriggerDecision.NONE
        }

        // Fast-path bypass (<0.05 ms on clean recordings): 100% bit-for-bit identical to classic Boersma+Viterbi
        if (!shouldTryAuxDenoise && !triggerDecision.triggered) {
            return PitchEnhancementOutcome(track = rawTrack)
        }

        var auxTrack: BoersmaPitchTrack? = null
        var fallbackStart: Int? = null
        var fallbackEnd: Int? = null
        if (shouldTryAuxDenoise) {
            val auxDenoised = AuxiliaryDenoiser.createInMemoryOrNull(rawPcm, sampleRate, snrDb)
            if (auxDenoised != null) {
                auxTrack = extractBoersmaViterbiPitchTrack(
                    pcm = auxDenoised.samples,
                    sampleRate = sampleRate,
                    normGender = normGender,
                    pitchRange = pitchRange,
                    computeSubharmonicRatio = false
                )
                if (allowExtremeLowSnrVadFallback && isSmartEngineActive(engineMode)) {
                    val auxVad = runCatching {
                        AcousticAlignPlatformBridge.detectSpeechVadV2(auxDenoised.samples, sampleRate)
                    }.getOrNull()
                    if (auxVad != null && auxVad.segments.isNotEmpty()) {
                        val auxFirstSec = auxVad.segments.first().startSec
                        val auxLastSec = auxVad.segments.last().endSec
                        if (auxFirstSec.isFinite() && auxLastSec.isFinite()) {
                            val pad40ms = safeRoundToInt(sampleRate * 0.040, 0)
                            val aStart = (safeRoundToInt(auxFirstSec * sampleRate, 0) - pad40ms)
                                .coerceIn(0, (rawPcm.samples.size - 1).coerceAtLeast(0))
                            val aEnd = (safeRoundToInt(auxLastSec * sampleRate, rawPcm.samples.size) + pad40ms)
                                .coerceIn((aStart + 1).coerceAtMost(rawPcm.samples.size), rawPcm.samples.size)
                            if (aEnd - aStart >= safeRoundToInt(sampleRate * 0.04, 128).coerceAtLeast(128)) {
                                fallbackStart = aStart
                                fallbackEnd = aEnd
                            }
                        }
                    }
                }
            }
        }

        // Under low SNR (<12 dB) without neural VAD, classic 2.5x-noiseFloor RMS VAD can clip off
        // part of the syllable; allow SwiftF0 to inspect the full audio span (bounded by MAX_NEURAL_F0_SPAN_SEC).
        val wideLowSnrScan = !rawVadHadSegments && snrDb < 12.0f && fallbackStart == null
        val effectiveStart = if (wideLowSnrScan) 0 else (fallbackStart ?: speechStartSample)
        val effectiveEnd = if (wideLowSnrScan) rawPcm.samples.size else (fallbackEnd ?: speechEndSample)
        val neuralTrack = if (triggerDecision.triggered) {
            estimateSwiftF0Track(
                pcm = rawPcm.samples,
                sampleRate = sampleRate,
                speechStartSample = effectiveStart,
                speechEndSample = effectiveEnd
            )
        } else {
            null
        }

        if (neuralTrack == null && auxTrack == null) {
            return PitchEnhancementOutcome(track = rawTrack)
        }

        val fused = fusePitchTracksWithJointViterbi(
            rawPcm = rawPcm.samples,
            sampleRate = sampleRate,
            rawTrack = rawTrack,
            snrDb = snrDb,
            neuralTrack = neuralTrack,
            auxDenoisedTrack = auxTrack
        )

        // When classic RMS VAD truncated low-SNR speech (<12 dB, no neural VAD) and fusion recovered
        // substantially more voiced frames outside the clipped RMS window, expand the window to cover
        // the rescued voiced trajectory.
        if (wideLowSnrScan && fused.voicedPitchList.size >= 5 &&
            (rawTrack.voicedPitchList.size < 3 || fused.voicedPitchList.size > (rawTrack.voicedPitchList.size * 1.35f).toInt())
        ) {
            val firstV = fused.frameIsVoicedSeq.indexOfFirst { it }
            val lastV = fused.frameIsVoicedSeq.indexOfLast { it }
            if (firstV >= 0 && lastV > firstV) {
                val rescuedStart = (firstV * fused.hopSize).coerceIn(0, (rawPcm.samples.size - 1).coerceAtLeast(0))
                val rescuedEnd = (lastV * fused.hopSize + fused.frameSize).coerceIn(rescuedStart + 1, rawPcm.samples.size)
                val pad50ms = (sampleRate * 0.050).roundToInt()
                if ((rescuedEnd - rescuedStart) > (speechEndSample - speechStartSample) + pad50ms) {
                    fallbackStart = minOf(speechStartSample, rescuedStart)
                    fallbackEnd = maxOf(speechEndSample, rescuedEnd)
                }
            }
        }

        return PitchEnhancementOutcome(
            track = fused,
            fallbackSpeechStartSample = fallbackStart,
            fallbackSpeechEndSample = fallbackEnd
        )
    }

    /**
     * Endpoint-preserving 3-point median despike + gentle [0.20, 0.60, 0.20] smoothing.
     * Deliberately avoids global-median octave doubling so wide-range Tone 3 / Tone 4
     * contours remain intact.
     */
    private fun cleanAndSmoothPitchSequence(raw: List<Float>): List<Float> {
        val n = raw.size
        if (n < 3) return raw.toList()

        val med = FloatArray(n)
        med[0] = raw[0]
        med[n - 1] = raw[n - 1]
        for (i in 1 until n - 1) {
            val a = raw[i - 1]
            val b = raw[i]
            val c = raw[i + 1]
            med[i] = maxOf(minOf(a, b), minOf(maxOf(a, b), c))
        }

        val out = ArrayList<Float>(n)
        out.add(0.75f * med[0] + 0.25f * med[1])
        for (i in 1 until n - 1) {
            out.add(0.20f * med[i - 1] + 0.60f * med[i] + 0.20f * med[i + 1])
        }
        out.add(0.25f * med[n - 2] + 0.75f * med[n - 1])
        return out
    }

    /**
     * Refines per-syllable voiced F0 frames to the true Tone-Bearing Unit (TBU) using `SegNetV2`
     * 8-channel manner/articulatory posteriors:
     * 1. Rejects voiceless obstruent / stop-closure micro-prosody leakage across 40ms Boersma windows.
     * 2. Locks the left boundary to the true rime onset (stripping `m-/n-/l-` & aspirated onsets).
     * 3. STRICTLY PROTECTS voiced nasal codas (`-m/-n/-ŋ`) on the right boundary — nasal-coda trimming
     *    is NEVER applied to F0 tone contours!
     * Returns null when [candidateFrameIndices] cannot be safely refined, signaling classic DSP fallback.
     */
    internal fun refineToneCoreFramesWithProfile(
        candidateFrameIndices: List<Int>,
        profile: SegAcousticProfile,
        hopSize: Int,
        frameSize: Int,
        sampleRate: Int,
        isShortTone: Boolean
    ): List<Int>? {
        if (candidateFrameIndices.isEmpty() || hopSize <= 0 || sampleRate <= 0 || profile.numFrames <= 0) {
            return null
        }
        val minRequired = (if (isShortTone) 3 else 5).coerceAtMost(candidateFrameIndices.size)

        fun centerSec(fIdx: Int): Double = (fIdx * hopSize + frameSize * 0.5) / sampleRate.toDouble()

        // 1. Frame-level voiceless obstruent / stop-closure / unvoiced rejection
        val voicedFiltered = ArrayList<Int>(candidateFrameIndices.size)
        for (f in candidateFrameIndices) {
            val t = centerSec(f)
            val pObs = profile.sample(t, SegAcousticProfile.CH_OBSTRUENT)
            val pStop = profile.sample(t, SegAcousticProfile.CH_STOP_CL)
            val voic = profile.sample(t, SegAcousticProfile.CH_VOICING)
            val son = profile.sample(t, SegAcousticProfile.CH_SONORITY)
            if ((pObs + pStop) < 0.40f && voic >= 0.38f && son >= 0.25f) {
                voicedFiltered.add(f)
            }
        }
        val working = if (voicedFiltered.size >= minRequired) voicedFiltered else candidateFrameIndices
        val n = working.size
        if (n <= minRequired) return working

        // Pre-sample channels on working frames
        val pV = FloatArray(n)
        val pN = FloatArray(n)
        val pObs = FloatArray(n)
        val pStop = FloatArray(n)
        val pGlide = FloatArray(n)
        val voic = FloatArray(n)
        val son = FloatArray(n)
        for (i in 0 until n) {
            val t = centerSec(working[i])
            pV[i] = profile.sample(t, SegAcousticProfile.CH_VOWEL)
            pN[i] = profile.sample(t, SegAcousticProfile.CH_NASAL)
            pObs[i] = profile.sample(t, SegAcousticProfile.CH_OBSTRUENT)
            pStop[i] = profile.sample(t, SegAcousticProfile.CH_STOP_CL)
            pGlide[i] = profile.sample(t, SegAcousticProfile.CH_LIQUID_GLIDE)
            voic[i] = profile.sample(t, SegAcousticProfile.CH_VOICING)
            son[i] = profile.sample(t, SegAcousticProfile.CH_SONORITY)
        }

        val suffixMaxVowel = FloatArray(n)
        var maxV = 0f
        for (i in n - 1 downTo 0) {
            if (pV[i] > maxV) maxV = pV[i]
            suffixMaxVowel[i] = maxV
        }

        // 2. Left boundary: lock true rime onset (skip m-/n-/l- & aspirated onset transitions, capped at 40%)
        val maxSkip = minOf((n * 0.40f).toInt(), (n - minRequired).coerceAtLeast(0))
        var rimeStart = 0
        var foundRimeOnset = false
        for (i in 0 until n) {
            val isLateralOnset = pGlide[i] > 0.55f && pV[i] < 0.30f && (i + 1 < n && suffixMaxVowel[i + 1] >= 0.50f)
            val isTrueRime = !isLateralOnset &&
                (pV[i] + 0.50f * pGlide[i] >= 0.42f) &&
                son[i] >= 0.50f &&
                (pObs[i] + pStop[i] < 0.28f)
            if (isTrueRime) {
                rimeStart = minOf(i, maxSkip)
                foundRimeOnset = true
                break
            }
        }
        if (!foundRimeOnset) {
            rimeStart = 0
        }

        // 3. Right boundary: strictly protect voiced nasal codas (-m/-n/-ŋ) and vocalic/glide TBU tails
        var rimeEnd = n - 1
        val minEnd = (rimeStart + minRequired - 1).coerceAtMost(n - 1)
        while (rimeEnd > minEnd) {
            val isTbuTail = (pV[rimeEnd] + pN[rimeEnd] + 0.60f * pGlide[rimeEnd] >= 0.35f) &&
                voic[rimeEnd] >= 0.35f &&
                son[rimeEnd] >= 0.30f
            if (isTbuTail) break
            rimeEnd--
        }

        return working.subList(rimeStart, rimeEnd + 1)
    }

    /**
     * Checks 10..40ms after [lastVoicedFrameIdx] for stop-closure probability `max(p_stop_cl) >= 0.38`
     * to reinforce checked-tone (入声 `-p/-t/-k/-ʔ`) abrupt-coda detection.
     */
    internal fun hasPostVoicedStopClosureEvidence(
        profile: SegAcousticProfile?,
        lastVoicedFrameIdx: Int,
        hopSize: Int,
        frameSize: Int,
        sampleRate: Int
    ): Boolean {
        if (profile == null || profile.numFrames <= 0 || hopSize <= 0 || sampleRate <= 0 || lastVoicedFrameIdx < 0) {
            return false
        }
        val lastCenterSec = (lastVoicedFrameIdx * hopSize + frameSize * 0.5) / sampleRate.toDouble()
        for (d in 1..4) {
            val pStop = profile.sample(lastCenterSec + d * 0.010, SegAcousticProfile.CH_STOP_CL)
            if (pStop >= 0.38f) return true
        }
        return false
    }

    /**
     * Multi-feature vowel-core Creaky Voice (Vocal Fry) detector:
     * - Restricts analysis to the steady-state interior [20%..76%] of the voiced syllable
     *   (never penalizes initial consonant transitions or natural low-tone tail drop on 214/51).
     * - When a confident [acousticProfile] is supplied, further restricts statistics to frames
     *   inside the neural vowel core (`p_vowel >= 0.45 && voicing >= 0.30`).
     * - Requires sufficient voiced duration (>= 14 frames, ~160ms) and active vowel amplitude.
     * - Identifies a frame as creaky only when harmonic periodicity is degraded OR subharmonic
     *   diplophonia is strong AND frame-to-frame pitch perturbation is irregular.
     * - Counts a creaky episode only when >= 4 consecutive vowel-core frames (~46ms) are creaky.
     */
    internal fun detectSustainedVowelCoreCreak(
        frameIsVoicedSeq: BooleanArray,
        framePitchHz: FloatArray,
        frameMaxAcf: FloatArray,
        frameRmsArr: FloatArray,
        frameSubharmonicRatio: FloatArray,
        maxVoicedFrameRms: Float,
        medianF0: Float,
        jitterPercent: Float,
        shimmerPercent: Float,
        acousticProfile: SegAcousticProfile? = null,
        hopSize: Int = 0,
        frameSize: Int = 0,
        sampleRate: Int = 0,
        framePitchSource: ByteArray? = null,
        snrDb: Float = 65f
    ): Int {
        val firstVoiced = frameIsVoicedSeq.indexOfFirst { it }
        val lastVoiced = frameIsVoicedSeq.indexOfLast { it }
        if (firstVoiced == -1 || lastVoiced - firstVoiced < 14 || medianF0 <= 44f) return 0

        // If overall glottal pulse jitter and shimmer are well within normal modal voice bounds,
        // it is physically modal speech, not creaky voice.
        if (jitterPercent < 3.2f && shimmerPercent < 9.5f) return 0

        val span = lastVoiced - firstVoiced
        val coreStart = firstVoiced + (span * 0.20f).toInt()
        val coreEnd = firstVoiced + (span * 0.76f).toInt()
        if (coreEnd - coreStart < 6) return 0

        val useNeuralVowelGate = if (acousticProfile != null && hopSize > 0 && sampleRate > 0) {
            val startSec = (firstVoiced * hopSize + frameSize * 0.5) / sampleRate.toDouble()
            val endSec = (lastVoiced * hopSize + frameSize * 0.5) / sampleRate.toDouble()
            FormantTrajectoryAndSpectrogramExtractor.computeNeuralSyllableConfidence(
                profile = acousticProfile,
                startSec = startSec,
                endSec = endSec
            ) >= 0.25f
        } else {
            false
        }

        val minActiveRms = maxVoicedFrameRms * 0.32f
        val minCreakyNnRms = maxVoicedFrameRms * 0.14f
        var consecutiveCreakyFrames = 0
        var sustainedCreakyEpisodes = 0

        for (f in coreStart..coreEnd) {
            val rms = frameRmsArr[f]
            val isNnLowFreqFrame = framePitchSource != null &&
                f < framePitchSource.size &&
                framePitchSource[f] == PITCH_SRC_NN &&
                snrDb >= 14f &&
                framePitchHz[f] in 46f..78f
            val effectiveMinRms = if (isNnLowFreqFrame) minCreakyNnRms else minActiveRms
            if (rms < effectiveMinRms || !frameIsVoicedSeq[f]) {
                if (consecutiveCreakyFrames >= 4) {
                    sustainedCreakyEpisodes++
                }
                consecutiveCreakyFrames = 0
                continue
            }
            if (useNeuralVowelGate && acousticProfile != null) {
                val tSec = (f * hopSize + frameSize * 0.5) / sampleRate.toDouble()
                val pVowel = acousticProfile.sample(tSec, SegAcousticProfile.CH_VOWEL)
                val voic = acousticProfile.sample(tSec, SegAcousticProfile.CH_VOICING)
                if (pVowel < 0.45f || voic < 0.30f) {
                    if (consecutiveCreakyFrames >= 4) {
                        sustainedCreakyEpisodes++
                    }
                    consecutiveCreakyFrames = 0
                    continue
                }
            }

            val f0 = framePitchHz[f]
            val prevF0 = if (f > firstVoiced && frameIsVoicedSeq[f - 1]) framePitchHz[f - 1] else f0
            val relJump = abs(f0 - prevF0) / maxOf(f0, prevF0, 1f)
            val acfPeak = frameMaxAcf[f]
            val subHarm = frameSubharmonicRatio[f]

            // True creaky phonation in active vowel core:
            // 1. Degraded periodicity (acfPeak in 0.48..0.62) with irregular cycle-to-cycle F0 or severe F0 drop
            // 2. Or strong subharmonic diplophonia (T0/2T0 alternation) with low F0
            // 3. Or clean-SNR neural-rescued creak where Boersma dropped out due to aperiodic / <65Hz glottal pulsing
            val isRoughAcf = acfPeak in 0.48f..0.62f && (relJump in 0.10f..0.45f || f0 < medianF0 * 0.72f)
            val isSubharmonicFry = subHarm > 1.05f ||
                (acfPeak < 0.72f && subHarm > 0.96f && (f0 < medianF0 * 0.76f || relJump > 0.06f))
            val isNeuralRescuedCreak = framePitchSource != null &&
                f < framePitchSource.size &&
                framePitchSource[f] == PITCH_SRC_NN &&
                snrDb >= 14f &&
                (f0 < 78f || (acfPeak < 0.62f && (f0 < medianF0 * 0.72f || relJump in 0.10f..0.45f)))

            if (isRoughAcf || isSubharmonicFry || isNeuralRescuedCreak) {
                consecutiveCreakyFrames++
            } else {
                if (consecutiveCreakyFrames >= 4) {
                    sustainedCreakyEpisodes++
                }
                consecutiveCreakyFrames = 0
            }
        }
        if (consecutiveCreakyFrames >= 4) {
            sustainedCreakyEpisodes++
        }

        return sustainedCreakyEpisodes
    }

    /**
     * Automatically derives a speaker's personal pitch range (P08..P92 on core vowel frames,
     * rejecting consonant onset spikes and <72Hz subharmonic creaky tails) and median voiced
     * syllable duration across recorded WAV files in the project directory.
     */
    /**
     * Lightweight F0 + voiced syllable duration extractor used exclusively by [resolveSpeakerCorpusStats].
     * Skips anti-aliased LPC decimation, Durand-Kerner complex polynomial root-finding, formant trajectories,
     * Jitter/Shimmer, and creaky detection (~8x faster per file than full [analyzeByGender]), and caches
     * per-file summaries so recording 1 new word in a 200-word project only scans that 1 new WAV file!
     */
    private fun extractQuickPitchSummary(file: File, speakerGender: String?): QuickPitchSummary? {
        if (!file.exists() || file.length() <= 1024L) return null
        val normGender = speakerGender?.trim() ?: ""
        val qKey = "v4_${file.absolutePath}_${file.lastModified()}_${file.length()}_$normGender"
        quickPitchCache[qKey]?.let { return it }
        val diskQpKey = AcousticFeatureDiskCache.buildQuickPitchKey(file, normGender)
        AcousticFeatureDiskCache.getQuickPitch(file, diskQpKey)?.let { diskCached ->
            quickPitchCache[qKey] = diskCached
            return diskCached
        }

        val decoded = WavPcmDecoder.decodeMonoFloat(file) ?: return null
        val pcm = decoded.samples
        if (pcm.size < 1024) return null
        val sampleRate = decoded.header.sampleRate.coerceIn(8000, 192000)

        val blockSize = 1024
        val blockCount = (pcm.size / blockSize).coerceAtLeast(1)
        val blockRms = FloatArray(blockCount)
        var maxBlockRms = 0f
        for (b in 0 until blockCount) {
            var sumSquare = 0.0
            val offset = b * blockSize
            val endIdx = (offset + blockSize).coerceAtMost(pcm.size)
            for (i in offset until endIdx) {
                val v = pcm[i]
                sumSquare += v * v
            }
            val rms = sqrt(sumSquare / (endIdx - offset).coerceAtLeast(1)).toFloat()
            blockRms[b] = rms
            if (rms > maxBlockRms) maxBlockRms = rms
        }

        val physBuf = FloatArray(blockCount)
        var physCount = 0
        for (b in 0 until blockCount) {
            val r = blockRms[b]
            if (r > 1.5e-4f) physBuf[physCount++] = r
        }
        if (physCount == 0) {
            for (b in 0 until blockCount) physBuf[b] = blockRms[b]
            physCount = blockCount
        }
        java.util.Arrays.sort(physBuf, 0, physCount)
        val floorTake = (physCount * 0.2).toInt().coerceAtLeast(1)
        var floorSum = 0.0
        for (i in 0 until floorTake) floorSum += physBuf[i]
        val noiseFloorEstimate = (floorSum / floorTake).toFloat()
        val vadThreshold = maxOf(noiseFloorEstimate * 2.5f, maxBlockRms * 0.10f, 0.003f)

        val firstSpeechBlock = blockRms.indexOfFirst { it >= vadThreshold }.takeIf { it >= 0 } ?: 0
        val lastSpeechBlock = blockRms.indexOfLast { it >= vadThreshold }.takeIf { it >= firstSpeechBlock } ?: (blockCount - 1)
        val speechStartSample = (firstSpeechBlock * blockSize).coerceAtLeast(0)
        val speechEndSample = ((lastSpeechBlock + 1) * blockSize).coerceAtMost(pcm.size)

        val pitchTrack = extractBoersmaViterbiPitchTrack(
            pcm = pcm,
            sampleRate = sampleRate,
            normGender = normGender,
            pitchRange = null,
            computeSubharmonicRatio = false
        )
        val voicedCount = pitchTrack.voicedPitchList.size
        if (voicedCount < 3) {
            val invalidSummary = QuickPitchSummary(false, 0, FloatArray(0))
            quickPitchCache[qKey] = invalidSummary
            AcousticFeatureDiskCache.putQuickPitch(file, diskQpKey, invalidSummary, deferFlush = true)
            return invalidSummary
        }

        val voicedDurationMs = ((voicedCount * pitchTrack.hopSize) * 1000L / sampleRate).toInt()
        val syllableBounds = detectAndAlignSyllableSegments(
            pcm = pcm,
            startSample = speechStartSample,
            endSample = speechEndSample,
            expectedCountHint = 0,
            sampleRate = sampleRate,
            labels = emptyList(),
            frameIsVoicedSeq = pitchTrack.frameIsVoicedSeq,
            hopSize = pitchTrack.hopSize,
            hasErhuaSuffix = false,
            engineMode = AcousticEngineMode.CLASSIC
        )
        val perSylDur = voicedDurationMs / syllableBounds.size.coerceAtLeast(1)

        // Collect modal-voice interior frames (rejecting creaky/breathy quiet tails & edge frames)
        val voicedIndices = ArrayList<Int>(voicedCount)
        for (f in 0 until pitchTrack.totalFrames) {
            if (pitchTrack.frameIsVoicedSeq[f] && pitchTrack.framePitchHz[f] > 0f) {
                voicedIndices.add(f)
            }
        }
        val peakVoicedRms = pitchTrack.maxVoicedFrameRms.coerceAtLeast(1e-4f)
        val modalList = ArrayList<Float>(voicedIndices.size)
        val startIdx = if (voicedIndices.size >= 4) 1 else 0
        val endIdx = if (voicedIndices.size >= 4) voicedIndices.size - 2 else voicedIndices.lastIndex
        for (k in startIdx..endIdx) {
            val f = voicedIndices[k]
            val hz = pitchTrack.framePitchHz[f]
            if (pitchTrack.frameRmsArr[f] >= peakVoicedRms * 0.18f &&
                pitchTrack.frameMaxAcf[f] >= 0.58f &&
                hz in 60f..500f
            ) {
                modalList.add(hz)
            }
        }
        if (modalList.isEmpty()) {
            for (hz in pitchTrack.voicedPitchList) {
                if (hz in 60f..500f) modalList.add(hz)
            }
        }
        val summary = QuickPitchSummary(true, perSylDur, modalList.toFloatArray())
        quickPitchCache[qKey] = summary
        AcousticFeatureDiskCache.putQuickPitch(file, diskQpKey, summary, deferFlush = true)
        return summary
    }

    /**
     * Extracts [QuickPitchSummary] for an arbitrary list of speaker WAV files, running in parallel
     * across [dspExecutor] workers when at least 8 files and 2 workers are available, then flushes
     * [AcousticFeatureDiskCache] once per affected project directory.
     */
    internal fun extractQuickPitchSummariesBatch(
        files: List<File>,
        speakerGender: String?
    ): List<QuickPitchSummary?> {
        if (files.isEmpty()) return emptyList()
        val summaries: List<QuickPitchSummary?> = if (files.size >= 8 && dspWorkerCount >= 2) {
            val futures = files.map { fileItem ->
                dspExecutor.submit<QuickPitchSummary?> {
                    try {
                        extractQuickPitchSummary(fileItem, speakerGender)
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            futures.map { f ->
                try {
                    f.get()
                } catch (_: Exception) {
                    null
                }
            }
        } else {
            files.map { fileItem ->
                try {
                    extractQuickPitchSummary(fileItem, speakerGender)
                } catch (_: Exception) {
                    null
                }
            }
        }
        files.mapNotNull { it.parentFile }
            .distinctBy { it.absolutePath }
            .forEach { projDir ->
                AcousticFeatureDiskCache.flushProject(projDir)
            }
        return summaries
    }

    /**
     * Automatically derives a speaker's personal pitch range (P08..P92 on core vowel frames,
     * rejecting consonant onset spikes and <72Hz subharmonic creaky tails) and median voiced
     * syllable duration across recorded WAV files in the project directory.
     */
    fun resolveSpeakerCorpusStats(
        projDir: File,
        speakerId: Long,
        speakerGender: String?,
        manualRange: Pair<Float, Float>?
    ): SpeakerCorpusAcousticStats? {
        if (!projDir.exists()) {
            return manualRange?.let { SpeakerCorpusAcousticStats(0, 0L, it, 280) }
        }

        val speakerFiles = if (speakerId > 0L) {
            projDir.listFiles { _, name ->
                name.endsWith(".wav") && name.contains("_speaker_${speakerId}_")
            }
        } else {
            projDir.listFiles { _, name -> name.endsWith(".wav") }
        } ?: return manualRange?.let { SpeakerCorpusAcousticStats(0, 0L, it, 280) }

        if (speakerFiles.size < 3) {
            return manualRange?.let { SpeakerCorpusAcousticStats(speakerFiles.size, 0L, it, 280) }
        }

        val normGender = speakerGender?.trim() ?: ""
        // Combine filename timestamp with file.lastModified() and file.length() so in-place edits/overwrites
        // (even within 1-second mtime granularity) always invalidate autoPitchCache.
        var latestMod = 0L
        var fileContentSig = 0L
        for (f in speakerFiles) {
            val fMod = f.lastModified()
            val fLen = f.length()
            val tsStr = f.name.substringAfterLast('_').removeSuffix(".wav")
            val parsedTs = tsStr.toLongOrNull() ?: fMod
            val effectiveMod = maxOf(parsedTs, fMod)
            if (effectiveMod > latestMod) latestMod = effectiveMod
            val perFileSig = ((fMod xor fLen) * 0x100000001b3L) xor (f.name.hashCode().toLong() * 31L) xor fLen
            fileContentSig += perFileSig
        }

        val lockKey = "v5_${projDir.absolutePath}_${speakerId}_${normGender}_${manualRange?.first?.toInt() ?: -1}_${manualRange?.second?.toInt() ?: -1}"
        val cacheKey = "${lockKey}_${fileContentSig}"
        autoPitchCache[cacheKey]?.let { cached ->
            if (cached.fileCount == speakerFiles.size && cached.latestModified == latestMod) {
                return cached
            }
        }

        val lock = corpusStatsLocks.getOrPut(lockKey) { Any() }
        synchronized(lock) {
            autoPitchCache[cacheKey]?.let { cached ->
                if (cached.fileCount == speakerFiles.size && cached.latestModified == latestMod) {
                    return cached
                }
            }

            val corePitches = ArrayList<Float>(speakerFiles.size * 16)
            val syllableVoicedDurs = ArrayList<Int>(speakerFiles.size)

            // Deduplicate by word prefix (pick latest take per word by filename timestamp) up to 120 tokens
            val latestPerWord = speakerFiles
                .groupBy { it.name.substringBeforeLast('_') }
                .values
                .mapNotNull { list ->
                    list.maxByOrNull { f ->
                        f.name.substringAfterLast('_').removeSuffix(".wav").toLongOrNull() ?: f.lastModified()
                    }
                }
                .take(120)

            val quickSummaries = extractQuickPitchSummariesBatch(latestPerWord, speakerGender)

            for (quick in quickSummaries) {
                if (quick != null && quick.isValidVoiced) {
                    if (quick.perSyllableVoicedMs in 35..1000) {
                        syllableVoicedDurs.add(quick.perSyllableVoicedMs)
                    }
                    for (hz in quick.interiorCorePitches) {
                        corePitches.add(hz)
                    }
                }
            }

            val medianDur = if (syllableVoicedDurs.size >= 3) {
                val sortedDurs = syllableVoicedDurs.sorted()
                sortedDurs[(sortedDurs.size * 0.60).toInt().coerceIn(0, sortedDurs.size - 1)]
            } else {
                280
            }

            if (manualRange != null) {
                val entry = SpeakerCorpusAcousticStats(speakerFiles.size, latestMod, manualRange, medianDur)
                autoPitchCache[cacheKey] = entry
                return entry
            }

            if (corePitches.size < 10) return null

            // Log-F0 IQR outlier guard + P05..P95 modal range (aligned with Praat pitch span)
            val sortedLog = corePitches.map { log10(it.toDouble().coerceAtLeast(50.0)) }.sorted()
            val q1 = sortedLog[(sortedLog.size * 0.25).toInt().coerceIn(0, sortedLog.lastIndex)]
            val q3 = sortedLog[(sortedLog.size * 0.75).toInt().coerceIn(0, sortedLog.lastIndex)]
            val iqr = (q3 - q1).coerceAtLeast(0.05)
            val cleanLog = sortedLog.filter { it in (q1 - 1.8 * iqr)..(q3 + 1.8 * iqr) }
                .ifEmpty { sortedLog }
            var pLow = 10.0.pow(cleanLog[(cleanLog.size * 0.05).toInt().coerceIn(0, cleanLog.lastIndex)])
                .toFloat().coerceAtLeast(60f)
            var pHigh = 10.0.pow(cleanLog[(cleanLog.size * 0.95).toInt().coerceIn(0, cleanLog.lastIndex)])
                .toFloat().coerceAtLeast(pLow + 25f)

            val logSpan = log10(pHigh.toDouble() / pLow.toDouble())
            if (logSpan < 0.168) {
                val geoMean = sqrt((pLow * pHigh).toDouble()).toFloat()
                val normG = speakerGender?.trim() ?: ""
                val regCenter = when {
                    normG == "女" || geoMean >= 175f -> 205f
                    normG == "男" || geoMean <= 145f -> 130f
                    else -> 165f
                }
                val anchoredCenter = geoMean * 0.65f + regCenter * 0.35f
                val halfSpanFactor = 10.0.pow(0.168 / 2.0).toFloat()
                pLow = minOf(pLow, anchoredCenter / halfSpanFactor).coerceAtLeast(60f)
                pHigh = maxOf(pHigh, anchoredCenter * halfSpanFactor).coerceAtLeast(pLow + 38f)
            }

            val entry = SpeakerCorpusAcousticStats(speakerFiles.size, latestMod, Pair(pLow, pHigh), medianDur)
            autoPitchCache[cacheKey] = entry
            return entry
        }
    }

    /**
     * Unified helper for UI screens to analyze a Word without any fake fallback values.
     */
    fun analyzeWordPhonetics(context: Context, word: Word, speakerGender: String?): PhoneticAcousticResult {
        val parts = extractSyllableUnits(word.text)
        val segmentCount = parts.size.coerceAtLeast(1)

        val sp = context.getSharedPreferences("speaker_prefs", Context.MODE_PRIVATE)
        val speakerId = word.recordingFile?.split("_speaker_")?.getOrNull(1)?.split("_")?.firstOrNull()?.toLongOrNull() ?: -1L
        val pMin = sp.getFloat("pitch_min_$speakerId", -1f)
        val pMax = sp.getFloat("pitch_max_$speakerId", -1f)
        val manualPitchRange = if (pMin > 40f && pMax > pMin + 15f) Pair(pMin, pMax) else null

        val recordingFile = word.recordingFile
        var audioFile: File? = null
        var realAnalysis: AnalysisResult? = null

        if (!recordingFile.isNullOrEmpty()) {
            val projDir = File(context.getExternalFilesDir(null), "project_${word.projectId}")
            val file = File(projDir, recordingFile)
            if (file.exists() && file.length() > 44L) {
                audioFile = file
                val corpusStats = resolveSpeakerCorpusStats(projDir, speakerId, speakerGender, manualPitchRange)
                realAnalysis = analyzeByGender(
                    file = file,
                    speakerGender = speakerGender,
                    segmentCount = segmentCount,
                    pitchRange = corpusStats?.pitchRange ?: manualPitchRange,
                    segmentLabels = parts,
                    speakerMedianVoicedMs = corpusStats?.medianVoicedDurationMs ?: -1
                )
            }
        }

        val filePath = "project_${word.projectId}/${word.recordingFile ?: S.archive.unrecordedPlaceholder}"
        val fileSizeKb = if (audioFile != null && audioFile.exists()) {
            audioFile.length().toDouble() / 1024.0
        } else {
            0.0
        }

        if (realAnalysis != null) {
            // Check if a cached speaker phonology report already has the corpus-level canonical category for this word
            val cachedCanonical = CorpusPhonologyAnalyzer.lookupCachedCanonicalMember(word.projectId, speakerId, word.id)
            return PhoneticAcousticResult(
                isValidVoiced = realAnalysis.isValidVoiced,
                pitchMean = realAnalysis.pitchMean,
                pitchMin = realAnalysis.pitchMin,
                pitchMax = realAnalysis.pitchMax,
                pitchRange = realAnalysis.pitchRange,
                isPitchCalibrated = realAnalysis.isPitchCalibrated,
                chaoToneNumbers = realAnalysis.chaoToneNumbers,
                toneCode = realAnalysis.toneCode,
                toneDesc = realAnalysis.toneDesc,
                toneTrajectory = realAnalysis.toneTrajectory,
                speakerF1 = realAnalysis.speakerF1,
                speakerF2 = realAnalysis.speakerF2,
                segmentCount = realAnalysis.segmentCount,
                segments = realAnalysis.segments,
                intensityDbfs = realAnalysis.intensityDbfs,
                peakDbfs = realAnalysis.peakDbfs,
                filePath = filePath,
                fileSizeKb = fileSizeKb,
                contourPoints = realAnalysis.contourPoints,
                snrDb = realAnalysis.snrDb,
                jitterPercent = realAnalysis.jitterPercent,
                shimmerPercent = realAnalysis.shimmerPercent,
                syllableToneNumbers = realAnalysis.syllableToneNumbers,
                speakerF3 = realAnalysis.speakerF3,
                formantTrajectories = realAnalysis.formantTrajectories,
                voicedDurationMs = realAnalysis.voicedDurationMs,
                isCheckedTone = realAnalysis.isCheckedTone,
                checkedToneRatio = realAnalysis.checkedToneRatio,
                canonicalToneNumbers = cachedCanonical?.canonicalChao ?: "",
                canonicalToneName = cachedCanonical?.canonicalCategoryName ?: "",
                isToneOutlier = cachedCanonical?.isOutlier ?: false,
                syllableCheckedFlags = realAnalysis.syllableCheckedFlags,
                syllableNeutralFlags = realAnalysis.syllableNeutralFlags,
                syllableVoicedMs = realAnalysis.syllableVoicedMs,
                usedAuxDenoiseForF0 = realAnalysis.usedAuxDenoiseForF0
            )
        }

        // Honest empty state when no audio file or no voiced frames exist (zero fabricated data)
        return PhoneticAcousticResult(
            isValidVoiced = false,
            pitchMean = 0f,
            pitchMin = 0f,
            pitchMax = 0f,
            pitchRange = S.acoustics.pitchUnavailable,
            isPitchCalibrated = false,
            chaoToneNumbers = "--",
            toneCode = S.acoustics.toneLowOrNoPitchCode,
            toneDesc = S.acoustics.toneLowOrLightDesc,
            toneTrajectory = S.acoustics.toneLowOrLightTrajectory,
            speakerF1 = emptyList(),
            speakerF2 = emptyList(),
            segmentCount = segmentCount,
            segments = emptyList(),
            intensityDbfs = -90f,
            peakDbfs = -90f,
            filePath = filePath,
            fileSizeKb = fileSizeKb,
            contourPoints = emptyList(),
            snrDb = 0f,
            jitterPercent = 0f,
            shimmerPercent = 0f
        )
    }

    data class ToneClassificationQuad(
        val chaoDigits: String,
        val toneCode: String,
        val shortDesc: String,
        val trajectoryText: String
    ) {
        val first: String get() = chaoDigits
        val second: String get() = toneCode
        val third: String get() = shortDesc
        val fourth: String get() = trajectoryText
        operator fun component5(): Boolean = false
    }

    /**
     * Statistically robust Chao 5-level tone classifier:
     * - Compensates natural physiological F0 declination (~0.18 Chao unit gentle tilt) so genuine
     *   level tones ([55], [44], [33], [22], [11]) are NOT misclassified as falling or dipping tones.
     * - Requires linear trend R² significance (>= 0.52) and >= 0.74 Chao-step excursion before
     *   rejecting the Level Tone null hypothesis.
     * - Recognizes Checked / Entering Short Tones (入声 / 促声短调: [5], [3], [21] 促).
     */
    fun classifyContourRobust(
        contourPoints: List<Float>,
        isValidVoiced: Boolean,
        isCalibrated: Boolean,
        isCheckedTone: Boolean = false
    ): ToneClassificationQuad {
        if (!isValidVoiced || contourPoints.size < 5) {
            return ToneClassificationQuad(
                "--",
                S.acoustics.toneLowOrNoPitchCode,
                S.acoustics.toneQuietOrShortDesc,
                S.acoustics.toneQuietOrShortTrajectory
            )
        }

        // Shi Feng (石锋) 5-equal-interval T-value mapping: [0, 0.2)->1, [0.2, 0.4)->2, [0.4, 0.6)->3, [0.6, 0.8)->4, [0.8, 1.0]->5
        fun toChaoDigit(norm: Float): Int = ((norm.coerceIn(0f, 0.9999f)) * 5f).toInt().coerceIn(0, 4) + 1

        val p0 = contourPoints[0]
        val p1 = contourPoints[1]
        val p2 = contourPoints[2]
        val p3 = contourPoints[3]
        val p4 = contourPoints[4]

        val calTag = if (isCalibrated) S.acoustics.calibratedTag else S.acoustics.singleWordEstimateTag

        // 1. Checked / Entering Short Tone (入声 / 促声短调)
        if (isCheckedTone) {
            val netDiff = p4 - p0
            val dStart = toChaoDigit(0.65f * p0 + 0.35f * p1)
            val dEnd = toChaoDigit(0.35f * p3 + 0.65f * p4)
            return when {
                netDiff <= -0.18f -> {
                    val fStart = maxOf(dStart, dEnd + 1).coerceAtMost(5)
                    val fEnd = minOf(dEnd, fStart - 1).coerceAtLeast(1)
                    val chaoStr = "$fStart$fEnd"
                    ToneClassificationQuad(
                        chaoStr,
                        S.acoustics.toneCheckedFallCode.withArgs("chao" to chaoStr),
                        S.acoustics.toneCheckedFallDesc.withArgs("calTag" to calTag),
                        S.acoustics.toneCheckedFallTrajectory.withArgs("chao" to chaoStr)
                    )
                }
                netDiff >= 0.18f -> {
                    val rStart = minOf(dStart, dEnd - 1).coerceAtLeast(1)
                    val rEnd = maxOf(dEnd, rStart + 1).coerceAtMost(5)
                    val chaoStr = "$rStart$rEnd"
                    ToneClassificationQuad(
                        chaoStr,
                        S.acoustics.toneCheckedRiseCode.withArgs("chao" to chaoStr),
                        S.acoustics.toneCheckedRiseDesc.withArgs("calTag" to calTag),
                        S.acoustics.toneCheckedRiseTrajectory.withArgs("chao" to chaoStr)
                    )
                }
                else -> {
                    val coreMean = (0.25f * p1 + 0.50f * p2 + 0.25f * p3)
                    val dShort = toChaoDigit(coreMean)
                    val chaoStr = "$dShort"
                    ToneClassificationQuad(
                        chaoStr,
                        S.acoustics.toneCheckedShortCode.withArgs("chao" to chaoStr),
                        S.acoustics.toneCheckedShortDesc.withArgs("calTag" to calTag),
                        S.acoustics.toneCheckedShortTrajectory.withArgs("chao" to chaoStr)
                    )
                }
            }
        }

        // 2. Smooth / Long Tone (舒声): Endpoint + Non-Linear Curvature Geometry
        // Properly handles J-shaped delayed rises (Mandarin T2), convex falls (Mandarin T4),
        // voiced-nasal onset ramps (m/n/l), final breathy droops, and genuine dipping tones (T3).
        val minInternal = minOf(p1, p2, p3)
        val maxInternal = maxOf(p1, p2, p3)
        val maxIdx = when {
            p1 >= p2 && p1 >= p3 -> 1
            p2 >= p3 -> 2
            else -> 3
        }

        val effStart = 0.72f * p0 + 0.28f * p1
        val effEnd = 0.25f * p3 + 0.75f * p4
        val rawDiff = effEnd - effStart
        // Natural subglottal declination compensation (~0.035 normalized units)
        val declinationCompFall = (effStart - effEnd) - 0.035f

        val fallLeg = effStart - minInternal
        val riseLeg = p4 - minInternal
        val dipDepth = minOf(fallLeg, riseLeg)

        val riseToPeak = maxInternal - effStart
        val fallFromPeak = maxInternal - p4
        val peakHeight = minOf(riseToPeak, fallFromPeak)

        // Guards against voiced-sonorant onset ramp (p0->p1 jump then plunge) and final breathy droop (p3->p4)
        val isOnsetRampToFall = (maxIdx == 1) && (p1 > p0) && ((p1 - p4) >= 1.8f * maxOf(0.05f, p1 - p0))
        val isRiseWithTailDroop = (maxIdx == 3) && (p3 > p4) && ((p3 - p0) >= 1.8f * maxOf(0.05f, p3 - p4))

        val bodyRise = if (isRiseWithTailDroop) maxOf(p4 - p1, p3 - p1) else (p4 - p1)
        val isJShapedRise = (p4 - minOf(p1, p2)) >= 0.175f &&
            (p4 - p1) >= 0.11f &&
            (p4 >= p3 - 0.03f) &&
            (fallLeg < 0.11f)
        val isConvexFall = (maxOf(p0, p1) - p4) >= 0.21f &&
            (p1 - p4) >= 0.16f &&
            (p4 <= p3 + 0.03f) &&
            (riseToPeak < 0.13f || isOnsetRampToFall)

        return when {
            // Dipping tone (e.g. 214, 213, 313): genuine low valley with bilateral fall & rise
            dipDepth >= 0.11f && fallLeg >= 0.10f && riseLeg >= 0.12f && minInternal <= 0.42f -> {
                val dLow = toChaoDigit(minInternal).coerceAtLeast(1)
                val sDig = maxOf(toChaoDigit(effStart), dLow + 1).coerceAtMost(5)
                val eDig = maxOf(toChaoDigit(maxOf(effEnd, p4 * 0.96f)), dLow + 1).coerceAtMost(5)
                val chaoStr = "$sDig$dLow$eDig"
                ToneClassificationQuad(
                    chaoStr,
                    S.acoustics.toneFallRiseCode.withArgs("chao" to chaoStr),
                    S.acoustics.toneFallRiseDesc.withArgs("calTag" to calTag),
                    S.acoustics.toneFallRiseTrajectory.withArgs("chao" to chaoStr)
                )
            }
            // Peaking / Convex tone (e.g. 242, 353): exclude asymmetric onset-ramp falls & tail-droop rises
            peakHeight >= 0.17f && riseToPeak >= 0.14f && fallFromPeak >= 0.14f &&
                !isOnsetRampToFall && !isRiseWithTailDroop -> {
                val dHigh = toChaoDigit(maxInternal).coerceAtMost(5)
                val sDig = minOf(toChaoDigit(effStart), dHigh - 1).coerceAtLeast(1)
                val eDig = minOf(toChaoDigit(effEnd), dHigh - 1).coerceAtLeast(1)
                val chaoStr = "$sDig$dHigh$eDig"
                ToneClassificationQuad(
                    chaoStr,
                    S.acoustics.toneRiseFallCode.withArgs("chao" to chaoStr),
                    S.acoustics.toneRiseFallDesc.withArgs("calTag" to calTag),
                    S.acoustics.toneRiseFallTrajectory.withArgs("chao" to chaoStr)
                )
            }
            // Rising tone (e.g. 35, 24, 13): supports both linear and J-shaped delayed rising contours
            (rawDiff >= 0.165f && p4 >= p2 + 0.08f && bodyRise >= 0.10f) ||
                isJShapedRise ||
                (isRiseWithTailDroop && (p3 - effStart) >= 0.22f) -> {
                val lowAnchor = if (fallLeg < 0.11f) minOf(effStart, p1) else effStart
                val highAnchor = if (isRiseWithTailDroop) p3 else maxOf(effEnd, 0.20f * p3 + 0.80f * p4)
                var rStart = toChaoDigit(lowAnchor)
                var rEnd = toChaoDigit(highAnchor)
                if (rStart >= rEnd) {
                    rStart = minOf(rStart, 4)
                    rEnd = (rStart + 1).coerceAtMost(5)
                }
                val chaoStr = "$rStart$rEnd"
                ToneClassificationQuad(
                    chaoStr,
                    S.acoustics.toneRisingCode.withArgs("chao" to chaoStr),
                    S.acoustics.toneRisingDesc.withArgs("calTag" to calTag),
                    S.acoustics.toneRisingTrajectory.withArgs("chao" to chaoStr)
                )
            }
            // Falling tone (e.g. 51, 52, 53, 42, 31, 21): supports convex high-falling & half-3rd low-falling
            (declinationCompFall >= 0.155f && p4 <= p2 - 0.06f) || isConvexFall -> {
                val highAnchor = when {
                    isOnsetRampToFall -> p1
                    riseToPeak < 0.12f -> maxOf(effStart, p0)
                    else -> effStart
                }
                val lowAnchor = minOf(effEnd, p4)
                var fStart = toChaoDigit(highAnchor)
                var fEnd = toChaoDigit(lowAnchor)
                if (fStart <= fEnd) {
                    fStart = maxOf(fStart, 2)
                    fEnd = (fStart - 1).coerceAtLeast(1)
                }
                val chaoStr = "$fStart$fEnd"
                ToneClassificationQuad(
                    chaoStr,
                    S.acoustics.toneFallingCode.withArgs("chao" to chaoStr),
                    S.acoustics.toneFallingDesc.withArgs("calTag" to calTag),
                    S.acoustics.toneFallingTrajectory.withArgs("chao" to chaoStr)
                )
            }
            // Level tone (55, 44, 33, 22, 11): steady vowel-body average with +0.015f declination recovery
            else -> {
                val steadyNorm = (0.12f * p0 + 0.28f * p1 + 0.30f * p2 + 0.22f * p3 + 0.08f * p4) + 0.015f
                val dLevel = toChaoDigit(steadyNorm)
                val chaoStr = "$dLevel$dLevel"
                ToneClassificationQuad(
                    chaoStr,
                    S.acoustics.toneLevelCode.withArgs("chao" to chaoStr),
                    S.acoustics.toneLevelDesc.withArgs("calTag" to calTag),
                    S.acoustics.toneLevelTrajectory.withArgs("chao" to chaoStr)
                )
            }
        }
    }

    private val ERHUA_NON_FUSING_PREFIXES = setOf("女", "童", "婴", "嬰", "幼", "孤", "胎", "宠", "寵", "健", "少")
    private val PAREN_GLOSS_REGEX = Regex("(\\([^)]*\\)|（[^）]*）|\\[[^\\]]*\\]|【[^】]*】|\\{[^}]*\\})")
    private val SLASH_IPA_GLOSS_REGEX = Regex("/[^/]+/")
    private val HASH_TAG_REGEX = Regex("#\\S+")
    private val PIPE_GLOSS_SPLIT_REGEX = Regex("\\s*[|｜]\\s*")
    private val LEADING_INDEX_REGEX = Regex("^\\d+[.、:：\\-)）_\\s]+(?=\\S)")
    private val TRAILING_HOMOPHONE_DIGIT_REGEX = Regex("(?<=\\p{IsHan})[0-9₀₁₂₃₄₅₆₇₈₉¹²³⁴⁵]+$")
    private val EXPLICIT_SYLLABLE_DOT_SPLIT_REGEX = Regex("[·•]+")
    private val COMBINING_OR_SUPRASEGMENTAL_REGEX = Regex("[\\p{M}ːˑˈˌ˥˦˧˨˩¹²³⁴⁵⁰⁶⁷⁸⁹₀₁₂₃₄₅₆₇₈₉͜͡]+")
    private val IPA_OR_LATIN_VOWEL_CLUSTER_REGEX = Regex(
        "[aeiouyvüɑɛəɔɪʊɯɤɨɐɒæøœɶɜɞʌʉɘɵʏɿʅʮʯɚɝāáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜ]+",
        RegexOption.IGNORE_CASE
    )
    private val PINYIN_TONE_SYL_REGEX = Regex("[a-zA-ZüÜvVɑɛəɔɪʊɯɤɿʅʮʯʰŋɲɕʑʂʐʈɖʔ]+[1-5]{1,3}")
    private val UPPERCASE_ASCII_PREFIX_COMPOUND_REGEX = Regex("^[A-Z]{1,3}(?=\\p{IsHan})")

    /**
     * Parses orthographic text into clean syllable unit labels without falsely counting:
     * - Unbracketed Pinyin / IPA annotations next to Hanzi (e.g. `啊 a`, `哀 ai`, `葡萄 putao`, `衣: i`),
     * - Slash-enclosed IPA transcriptions (`衣 /i/`, `/ai/`, `/aːi/`),
     * - Pipe remarks (`衣 | [i]`), `#tags`, parenthetical glosses (`日头(白读)`), or numbering (`01. 葡萄`, `01 衣`, `衣1`),
     * - Apical vowels (`ɿ`, `ʅ`, `ʮ`, `ʯ`), IPA length marks (`ː`), or Chao tone letters (`˥˦˧˨˩`).
     */
    fun extractSyllableUnits(rawText: String): List<String> {
        val normalizedRaw = java.text.Normalizer.normalize(rawText.trim(), java.text.Normalizer.Form.NFC)
        if (normalizedRaw.isEmpty()) return listOf(S.common.syllableFallback.withArgs("index" to 1))

        // 1. Keep primary headword before pipe gloss (`衣 | i | clothes` -> `衣`), strip `#tags`
        val headBeforePipe = normalizedRaw.split(PIPE_GLOSS_SPLIT_REGEX).firstOrNull()?.trim().orEmpty()
            .let { HASH_TAG_REGEX.replace(it, " ").trim() }
            .ifEmpty { normalizedRaw }

        // 2. Strip bracketed glosses `(...)`, `[...]`, `【...】` unless the entire item is inside brackets
        val strippedParens = PAREN_GLOSS_REGEX.replace(headBeforePipe, " ").trim()
        val afterParens = if (strippedParens.isNotEmpty()) {
            strippedParens
        } else {
            headBeforePipe.trim('(', ')', '（', '）', '[', ']', '【', '】', '{', '}').trim()
        }

        // 3. Strip slash-enclosed IPA `/.../` when accompanied by orthographic text (e.g. `衣 /i/` -> `衣`),
        //    or unwrap pure IPA `/ai/` -> `ai` when the item itself is an IPA token.
        val strippedSlashes = SLASH_IPA_GLOSS_REGEX.replace(afterParens, " ").trim()
        val afterSlashes = if (strippedSlashes.isNotEmpty()) {
            strippedSlashes
        } else {
            afterParens.trim('/').trim()
        }

        // 4. Strip leading item numbers (`01. `, `01 `, `1、`) and trailing homophone digits (`衣1`)
        val baseText = LEADING_INDEX_REGEX.replace(afterSlashes, "")
            .trim()
            .let { TRAILING_HOMOPHONE_DIGIT_REGEX.replace(it, "").trim() }
            .ifEmpty { afterSlashes.ifEmpty { normalizedRaw } }

        // 5. Explicit interpunct syllable separator (`·` / `•`) when user intentionally wrote syllable dots
        if (EXPLICIT_SYLLABLE_DOT_SPLIT_REGEX.containsMatchIn(baseText)) {
            val explicitParts = baseText.split(EXPLICIT_SYLLABLE_DOT_SPLIT_REGEX)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (explicitParts.isNotEmpty()) return explicitParts
        }

        // 6. If the headword contains Hanzi characters:
        //    Unbracketed lowercase Pinyin / IPA annotations (`啊 a`, `哀 ai`, `葡萄 putao`, `衣 i`, `衣: i`)
        //    are phonetic glosses for the Hanzi, NOT extra spoken syllables!
        //    Only preserve attached uppercase ASCII letter prefixes in genuine compounds (`T恤`, `U盘`, `B超`).
        val hasHan = baseText.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
        if (hasHan) {
            val hanUnits = ArrayList<String>()
            val prefixMatch = UPPERCASE_ASCII_PREFIX_COMPOUND_REGEX.find(baseText)
            val scanStart = if (prefixMatch != null) {
                // e.g. "T恤" -> ["T", "恤"], "U盘" -> ["U", "盘"]
                for (ch in prefixMatch.value) {
                    hanUnits.add(ch.toString())
                }
                prefixMatch.range.last + 1
            } else 0

            var idx = scanStart
            while (idx < baseText.length) {
                val cp = baseText.codePointAt(idx)
                val charCnt = Character.charCount(cp)
                if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                    hanUnits.add(String(Character.toChars(cp)))
                }
                idx += charCnt
            }
            if (hanUnits.isNotEmpty()) return hanUnits
        }

        // 7. Pure alphabetic / Pinyin / IPA item (no Hanzi present)
        val units = mutableListOf<String>()
        val alphaBuffer = StringBuilder()

        fun flushAlphaBuffer() {
            if (alphaBuffer.isEmpty()) return
            val wordChunk = alphaBuffer.toString()
            alphaBuffer.clear()
            units.addAll(splitAlphabeticOrPinyinIntoSyllables(wordChunk))
        }

        var i = 0
        while (i < baseText.length) {
            val cp = baseText.codePointAt(i)
            val charCnt = Character.charCount(cp)
            val ch = baseText[i]
            val isPhoneticOrWordChar = Character.isLetterOrDigit(cp) ||
                Character.getType(cp).let {
                    it == Character.NON_SPACING_MARK.toInt() ||
                        it == Character.MODIFIER_LETTER.toInt() ||
                        it == Character.MODIFIER_SYMBOL.toInt()
                } ||
                ch in "ɑɛəɔɪʊɯɤɨɐɒæøœɶɜɞʌʉɘɵʏɿʅʮʯɚɝüʰŋɲɕʑʂʐʈɖʔːˑ˥˦˧˨˩"
            if (isPhoneticOrWordChar) {
                alphaBuffer.append(baseText, i, i + charCnt)
            } else {
                flushAlphaBuffer()
            }
            i += charCnt
        }
        flushAlphaBuffer()

        return units.ifEmpty {
            listOf(normalizedRaw.take(8).ifBlank { S.common.syllableFallback.withArgs("index" to 1) })
        }
    }

    private fun splitAlphabeticOrPinyinIntoSyllables(token: String): List<String> {
        val clean = token.trim()
        if (clean.isEmpty()) return emptyList()
        if (clean.all { it.isDigit() }) return listOf(clean)

        // 1. Pinyin / Jyutping / IPA with explicit tone digits per syllable (e.g. "ma1ma2", "pu35tau2", vs single "ma214")
        val toneMatches = PINYIN_TONE_SYL_REGEX.findAll(clean).map { it.value }.toList()
        if (toneMatches.size >= 2 && toneMatches.sumOf { it.length } >= clean.length - 1) {
            return toneMatches
        }
        if (toneMatches.size == 1 && toneMatches.first().length == clean.length) {
            return listOf(clean)
        }

        // 2. Strip combining diacritics, length marks (`ː`), and Chao tone letters (`˥˦˧˨˩`) before counting
        //    vowel-cluster nuclei so `/aːi/`, `ɑ̃`, `ma˥˩`, `ɿ`, `ʅ`, `iau` each count as 1 contiguous nucleus!
        val skeleton = COMBINING_OR_SUPRASEGMENTAL_REGEX.replace(clean, "")
        if (skeleton.isEmpty()) return listOf(clean)

        // Syllabic nasals (`m`, `n`, `ŋ`, `ng`, `hm`, `hng`) without oral vowels are 1 syllable
        val vowelMatches = IPA_OR_LATIN_VOWEL_CLUSTER_REGEX.findAll(skeleton).toList()
        if (vowelMatches.size <= 1) return listOf(clean)

        val effectiveVowelSpans = if (
            vowelMatches.size >= 2 &&
            skeleton.length >= 4 &&
            skeleton.endsWith("e", ignoreCase = true) &&
            vowelMatches.last().range.last == skeleton.lastIndex &&
            vowelMatches.last().value.length == 1 &&
            !(skeleton.length >= 4 && skeleton.endsWith("le", ignoreCase = true) && skeleton[skeleton.length - 3] !in "aeiouAEIOU")
        ) {
            // Trailing silent '-e' in words like "cake", "time", "stone" (excluding syllabic "-Cle" like "apple", "table")
            vowelMatches.dropLast(1)
        } else {
            vowelMatches
        }

        val sylCount = effectiveVowelSpans.size.coerceIn(1, 6)
        if (sylCount <= 1) return listOf(clean)

        // Slice readable chunks proportionally across `clean`
        val cuts = ArrayList<Int>(sylCount + 1)
        cuts.add(0)
        for (idx in 0 until sylCount - 1) {
            val leftEnd = effectiveVowelSpans[idx].range.last + 1
            val rightStart = effectiveVowelSpans[idx + 1].range.first
            val skelCut = ((leftEnd + rightStart + 1) / 2).coerceIn(1, skeleton.length - 1)
            val mappedCut = ((skelCut.toDouble() / skeleton.length.toDouble()) * clean.length)
                .roundToInt()
                .coerceIn(cuts.last() + 1, clean.length - 1)
            cuts.add(mappedCut)
        }
        cuts.add(clean.length)

        val res = ArrayList<String>(sylCount)
        for (idx in 0 until cuts.size - 1) {
            if (cuts[idx + 1] > cuts[idx]) {
                res.add(clean.substring(cuts[idx], cuts[idx + 1]))
            }
        }
        return res.ifEmpty { listOf(clean) }
    }

    /**
     * Hybrid Acoustic + Orthographic Syllable Detector & Boundary Aligner with Creaky-Voice Protection:
     * - Builds both a 10ms sonorant-weighted envelope and a low-pass (`<= 900 Hz`) glottal continuity detector
     *   so mid-syllable creaky voice / vocal fry (`[214]`, `[313]`, glottalized tones where ACF drops `< 0.48`
     *   while low-frequency glottal pulses remain active) is recognized as continuous sonorant voicing rather than
     *   a voiceless consonant break!
     * - When `expectedCountHint == 1` (single-syllable wordlist item), NEVER splits into multiple syllables unless
     *   there is a genuine silent/stop-closure pause (`>= 60ms` at `<= 14%` of both flanking syllable peaks)
     *   separating two independent sustained (`>= 80ms`) voiced vowel nuclei.
     * - Aligns multi-syllable boundaries to true inter-nuclear consonant/voicing valleys across uneven durations.
     */
    private data class SyllableSegmentationResult(
        val bounds: List<Triple<Int, Int, String>>,
        val acousticProfile: SegAcousticProfile?
    )

    private fun extractSingleSyllableAcousticProfileFromPcm(
        pcm: FloatArray,
        sampleRate: Int,
        startSample: Int,
        endSample: Int
    ): SegAcousticProfile? {
        if (pcm.isEmpty() || sampleRate < 4000 || endSample <= startSample) return null
        val startSec = startSample.toDouble() / sampleRate
        val endSec = endSample.toDouble() / sampleRate
        val spanSec = endSec - startSec
        if (!spanSec.isFinite() || spanSec < 0.04 || spanSec > MAX_NEURAL_ALIGN_SPAN_SEC) return null

        val padSamples = (sampleRate * 0.65).roundToInt().coerceAtLeast(0)
        val sliceStart = (startSample - padSamples).coerceAtLeast(0)
        val sliceEnd = (endSample + padSamples).coerceAtMost(pcm.size)
        if (sliceEnd <= sliceStart) return null

        val pcmSlice = if (sliceStart == 0 && sliceEnd == pcm.size) {
            pcm
        } else {
            pcm.copyOfRange(sliceStart, sliceEnd)
        }
        val samplesOriginSec = sliceStart.toDouble() / sampleRate
        return runCatching {
            AcousticAlignPlatformBridge.extractAcousticProfileSegV2(
                samples = pcmSlice,
                sampleRate = sampleRate,
                samplesOriginSec = samplesOriginSec,
                startSec = startSec,
                endSec = endSec
            )
        }.getOrNull()
    }

    private fun detectAndAlignSyllableSegments(
        pcm: FloatArray,
        startSample: Int,
        endSample: Int,
        expectedCountHint: Int,
        sampleRate: Int,
        labels: List<String>,
        frameIsVoicedSeq: BooleanArray,
        hopSize: Int,
        hasErhuaSuffix: Boolean = false,
        wavFile: File? = null,
        engineMode: AcousticEngineMode = defaultEngineMode
    ): List<Triple<Int, Int, String>> {
        return detectAndAlignSyllableSegmentsWithProfile(
            pcm = pcm,
            startSample = startSample,
            endSample = endSample,
            expectedCountHint = expectedCountHint,
            sampleRate = sampleRate,
            labels = labels,
            frameIsVoicedSeq = frameIsVoicedSeq,
            hopSize = hopSize,
            hasErhuaSuffix = hasErhuaSuffix,
            wavFile = wavFile,
            engineMode = engineMode,
            wantAcousticProfile = false
        ).bounds
    }

    private fun detectAndAlignSyllableSegmentsWithProfile(
        pcm: FloatArray,
        startSample: Int,
        endSample: Int,
        expectedCountHint: Int,
        sampleRate: Int,
        labels: List<String>,
        frameIsVoicedSeq: BooleanArray,
        hopSize: Int,
        hasErhuaSuffix: Boolean = false,
        wavFile: File? = null,
        engineMode: AcousticEngineMode = defaultEngineMode,
        wantAcousticProfile: Boolean = false
    ): SyllableSegmentationResult {
        val activeLen = (endSample - startSample).coerceAtLeast(512)
        val activeDurMs = (activeLen * 1000L / sampleRate.coerceAtLeast(8000)).toInt()
        if (activeLen < 4096 || activeDurMs < 150) {
            val singleLbl = if (labels.isNotEmpty()) labels.joinToString("") else S.common.syllableFallback.withArgs("index" to 1)
            val profile = if (wantAcousticProfile && isSmartEngineActive(engineMode)) {
                extractSingleSyllableAcousticProfileFromPcm(pcm, sampleRate, startSample, endSample)
            } else {
                null
            }
            return SyllableSegmentationResult(
                bounds = listOf(Triple(startSample, endSample, singleLbl)),
                acousticProfile = profile
            )
        }

        val step = (sampleRate / 100).coerceAtLeast(80) // 10ms step
        val numSteps = (activeLen / step).coerceAtLeast(8)
        val rawRmsStep = FloatArray(numSteps)
        val rawZcrHzStep = FloatArray(numSteps)
        val lowBandRatioStep = FloatArray(numSteps)
        val periodicVoicedStep = BooleanArray(numSteps)

        // 1st-order low-pass filter (~900 Hz cutoff) distinguishes low-frequency creaky glottal pulses
        // from high-frequency voiceless fricatives/aspiration and silent closures.
        val lpAlpha = exp(-2.0 * Math.PI * 900.0 / sampleRate.coerceAtLeast(8000)).toFloat()
        val oneMinusLpAlpha = 1.0f - lpAlpha
        var maxStepRawRms = 1e-6f

        for (i in 0 until numSteps) {
            val s = startSample + i * step
            val e = (s + step * 2).coerceAtMost(endSample)
            val winN = (e - s).coerceAtLeast(1)
            var sumSq = 0.0
            var lpSumSq = 0.0
            var lpState = pcm[s]
            var zc = 0
            for (k in s until e) {
                val v = pcm[k]
                sumSq += v * v
                lpState = oneMinusLpAlpha * v + lpAlpha * lpState
                lpSumSq += lpState * lpState
                if (k > s && (v >= 0f) != (pcm[k - 1] >= 0f)) zc++
            }
            val rms = sqrt(sumSq / winN).toFloat()
            val lpRms = sqrt(lpSumSq / winN).toFloat()
            val zcrHz = zc.toFloat() * sampleRate / (2.0f * winN)

            rawRmsStep[i] = rms
            rawZcrHzStep[i] = zcrHz
            lowBandRatioStep[i] = if (rms > 1e-6f) (lpRms / rms).coerceIn(0f, 1.2f) else 0f
            if (rms > maxStepRawRms) maxStepRawRms = rms

            val fIdx = if (hopSize > 0 && frameIsVoicedSeq.isNotEmpty()) {
                (((s + e) / 2) / hopSize).coerceIn(0, frameIsVoicedSeq.lastIndex)
            } else -1
            periodicVoicedStep[i] = if (fIdx >= 0) frameIsVoicedSeq[fIdx] else (zcrHz < 4850f)
        }

        val rawSonorant = FloatArray(numSteps)
        val stepVoiced = BooleanArray(numSteps)
        for (i in 0 until numSteps) {
            val rms = rawRmsStep[i]
            val zcrHz = rawZcrHzStep[i]
            val lpRatio = lowBandRatioStep[i]
            val isPeriodic = periodicVoicedStep[i]
            // Creaky / vocal-fry continuity: irregular glottal pulses lose ACF periodicity (`!isPeriodic`)
            // yet retain active vowel energy, low sample-rate-invariant ZCR (`<= 3640 Hz`), and dominant low-band energy (`>= 0.58`).
            val isCreakySonorant = !isPeriodic &&
                rms >= maxStepRawRms * 0.15f &&
                zcrHz <= 3640f &&
                lpRatio >= 0.58f

            val isSonorant = isPeriodic || isCreakySonorant
            stepVoiced[i] = isSonorant

            val zcrWeight = (1.0f - ((zcrHz - 3750f).coerceAtLeast(0f) / 7350f)).coerceIn(0.12f, 1.0f)
            val voiceWeight = when {
                isPeriodic -> 1.0f
                isCreakySonorant -> 0.88f
                else -> 0.28f
            }
            rawSonorant[i] = rms * zcrWeight * voiceWeight
        }

        // 5-tap Gaussian smoothing (~40ms effective kernel) on both sonorant and raw amplitude envelopes
        val kernel = floatArrayOf(0.12f, 0.22f, 0.32f, 0.22f, 0.12f)
        val smoothEnv = FloatArray(numSteps)
        val smoothRawRms = FloatArray(numSteps)
        var maxEnv = 1e-6f
        for (i in 0 until numSteps) {
            var accSon = 0f
            var accRaw = 0f
            for (k in -2..2) {
                val idx = (i + k).coerceIn(0, numSteps - 1)
                val w = kernel[k + 2]
                accSon += rawSonorant[idx] * w
                accRaw += rawRmsStep[idx] * w
            }
            smoothEnv[i] = accSon
            smoothRawRms[i] = accRaw
            if (accSon > maxEnv) maxEnv = accSon
        }

        // Locate candidate local maxima (vowel nuclei)
        val rawPeaks = ArrayList<Int>()
        for (i in 2 until numSteps - 2) {
            val v = smoothEnv[i]
            if (v >= maxEnv * 0.18f &&
                v >= smoothEnv[i - 1] && v >= smoothEnv[i + 1] &&
                v >= smoothEnv[i - 2] && v >= smoothEnv[i + 2]
            ) {
                if (rawPeaks.isNotEmpty() && i - rawPeaks.last() < 8) {
                    if (v > smoothEnv[rawPeaks.last()]) {
                        rawPeaks[rawPeaks.lastIndex] = i
                    }
                } else {
                    rawPeaks.add(i)
                }
            }
        }
        if (rawPeaks.isEmpty()) {
            var bestIdx = numSteps / 2
            for (i in 0 until numSteps) {
                if (smoothEnv[i] > smoothEnv[bestIdx]) bestIdx = i
            }
            rawPeaks.add(bestIdx)
        }

        fun valleyStatsBetween(pLeft: Int, pRight: Int): Triple<Int, Float, Int> {
            var minStep = (pLeft + pRight) / 2
            var minVal = Float.MAX_VALUE
            var unvoicedCount = 0
            for (k in (pLeft + 1) until pRight) {
                if (!stepVoiced[k]) unvoicedCount++
                val penalty = if (!stepVoiced[k]) 0.75f else 1.0f
                val eff = smoothEnv[k] * penalty
                if (eff < minVal) {
                    minVal = eff
                    minStep = k
                }
            }
            val refPeak = minOf(smoothEnv[pLeft], smoothEnv[pRight]).coerceAtLeast(1e-6f)
            val dipRatio = (smoothEnv[minStep] / refPeak).coerceIn(0f, 1f)
            return Triple(minStep, dipRatio, unvoicedCount)
        }

        fun sustainedSonorantCoreSteps(peakIdx: Int): Int {
            val thresh = smoothEnv[peakIdx] * 0.34f
            var left = peakIdx
            while (left > 0 && smoothEnv[left - 1] >= thresh && stepVoiced[left - 1]) left--
            var right = peakIdx
            while (right < numSteps - 1 && smoothEnv[right + 1] >= thresh && stepVoiced[right + 1]) right++
            return (right - left + 1)
        }

        fun hasGenuinePauseBetween(pLeft: Int, pRight: Int): Boolean {
            if (pRight - pLeft < 18) return false
            if (sustainedSonorantCoreSteps(pLeft) < 8 || sustainedSonorantCoreSteps(pRight) < 8) return false
            val flankRefRms = minOf(smoothRawRms[pLeft], smoothRawRms[pRight]).coerceAtLeast(1e-6f)
            val silenceCeiling = flankRefRms * 0.15f
            var maxQuietRun = 0
            var curQuietRun = 0
            for (k in (pLeft + 1) until pRight) {
                val isSilentOrVoicelessClosure = rawRmsStep[k] <= silenceCeiling ||
                    (!stepVoiced[k] && smoothRawRms[k] <= flankRefRms * 0.18f)
                if (isSilentOrVoicelessClosure) {
                    curQuietRun++
                    if (curQuietRun > maxQuietRun) maxQuietRun = curQuietRun
                } else {
                    curQuietRun = 0
                }
            }
            return maxQuietRun >= 6 // >= 60ms genuine silent/closure pause between independent vowel nuclei
        }

        // Prune micro-ripples within a single vowel plateau (dipRatio > 0.76 and zero unvoiced break)
        val candidatePeaks = ArrayList<Int>(rawPeaks)
        var changed = true
        while (changed && candidatePeaks.size > 1) {
            changed = false
            for (i in 0 until candidatePeaks.size - 1) {
                val pA = candidatePeaks[i]
                val pB = candidatePeaks[i + 1]
                val (_, dipRatio, unvCnt) = valleyStatsBetween(pA, pB)
                if ((pB - pA) < 9 || (dipRatio > 0.72f && unvCnt <= 1)) {
                    val dropIdx = if (smoothEnv[pA] >= smoothEnv[pB]) i + 1 else i
                    candidatePeaks.removeAt(dropIdx)
                    changed = true
                    break
                }
            }
        }

        // Count strictly separated acoustic syllables (for expectedCountHint >= 2 promotion)
        val strongPeaks = ArrayList<Int>()
        for (p in candidatePeaks) {
            if (smoothEnv[p] < maxEnv * 0.26f || sustainedSonorantCoreSteps(p) < 6) continue
            if (strongPeaks.isEmpty()) {
                strongPeaks.add(p)
            } else {
                val prev = strongPeaks.last()
                val (_, dipRatio, unvCnt) = valleyStatsBetween(prev, p)
                val clearConsonantOrPauseBreak = (p - prev) >= 15 &&
                    (dipRatio <= 0.24f || (unvCnt >= 5 && dipRatio <= 0.38f))
                if (clearConsonantOrPauseBreak) {
                    strongPeaks.add(p)
                } else if (smoothEnv[p] > smoothEnv[prev] && dipRatio > 0.55f) {
                    strongPeaks[strongPeaks.lastIndex] = p
                }
            }
        }
        val strongAcousticCount = strongPeaks.size.coerceIn(1, 6)

        // Strict pause-separated peaks exclusively for expectedCountHint == 1 (monosyllabic items):
        // Protects dipping tones ([214], [313]) with mid-vowel creaky voice from EVER splitting unless
        // the speaker genuinely uttered multiple syllables separated by a >= 60ms silent/closure gap.
        val pauseSeparatedSingleOverridePeaks = ArrayList<Int>()
        for (p in candidatePeaks) {
            if (smoothEnv[p] < maxEnv * 0.28f || sustainedSonorantCoreSteps(p) < 8) continue
            if (pauseSeparatedSingleOverridePeaks.isEmpty()) {
                pauseSeparatedSingleOverridePeaks.add(p)
            } else {
                val prev = pauseSeparatedSingleOverridePeaks.last()
                if (hasGenuinePauseBetween(prev, p)) {
                    pauseSeparatedSingleOverridePeaks.add(p)
                } else if (smoothEnv[p] > smoothEnv[prev]) {
                    pauseSeparatedSingleOverridePeaks[pauseSeparatedSingleOverridePeaks.lastIndex] = p
                }
            }
        }
        val pauseSeparatedCount = pauseSeparatedSingleOverridePeaks.size.coerceIn(1, 6)

        // Fuse orthographic hint with acoustic syllable evidence
        val targetCount = when {
            expectedCountHint <= 0 -> {
                // Unsupervised mode (e.g. corpus median syllable duration scan)
                val medPeaks = ArrayList<Int>()
                for (p in candidatePeaks) {
                    if (smoothEnv[p] < maxEnv * 0.26f || sustainedSonorantCoreSteps(p) < 7) continue
                    if (medPeaks.isEmpty()) {
                        medPeaks.add(p)
                    } else {
                        val prev = medPeaks.last()
                        val (_, dipRatio, unvCnt) = valleyStatsBetween(prev, p)
                        if ((p - prev) >= 15 && (dipRatio <= 0.26f || (unvCnt >= 5 && dipRatio <= 0.40f))) {
                            medPeaks.add(p)
                        } else if (smoothEnv[p] > smoothEnv[prev] && dipRatio > 0.55f) {
                            medPeaks[medPeaks.lastIndex] = p
                        }
                    }
                }
                medPeaks.size.coerceIn(1, 6)
            }
            expectedCountHint == 1 -> {
                // Only promote a single-syllable item when genuine silent/closure pauses separate >= 2 vowel nuclei!
                if (activeDurMs >= 450 && pauseSeparatedCount >= 2) {
                    pauseSeparatedCount
                } else {
                    1
                }
            }
            else -> {
                // expectedCountHint >= 2
                if (hasErhuaSuffix && candidatePeaks.size < expectedCountHint && activeDurMs < expectedCountHint * 245) {
                    (expectedCountHint - 1).coerceAtLeast(1)
                } else if (strongAcousticCount > expectedCountHint && activeDurMs >= strongAcousticCount * 240) {
                    strongAcousticCount
                } else {
                    expectedCountHint
                }
            }
        }

        // Resolve clean syllable labels matching targetCount
        val resolvedLabels: List<String> = when {
            targetCount == 1 -> {
                val merged = if (labels.isNotEmpty()) {
                    if (hasErhuaSuffix && labels.size == 2) labels.joinToString("") else labels.first()
                } else S.common.syllableFallback.withArgs("index" to 1)
                listOf(merged)
            }
            labels.size == targetCount -> labels
            hasErhuaSuffix && labels.size == targetCount + 1 && targetCount >= 1 -> {
                labels.dropLast(2) + listOf(labels[labels.size - 2] + labels.last())
            }
            labels.size == 1 && targetCount > 1 -> {
                val base = labels.first().ifBlank { S.common.wordFallback.withArgs("index" to "") }
                (1..targetCount).map { idx -> "$base·$idx" }
            }
            else -> {
                (0 until targetCount).map { idx -> labels.getOrNull(idx) ?: S.common.syllableFallback.withArgs("index" to idx + 1) }
            }
        }

        if (targetCount <= 1) {
            val singleProfile = if (wantAcousticProfile && isSmartEngineActive(engineMode)) {
                extractSingleSyllableAcousticProfileFromPcm(pcm, sampleRate, startSample, endSample)
            } else {
                null
            }
            return SyllableSegmentationResult(
                bounds = listOf(Triple(startSample, endSample, resolvedLabels.first())),
                acousticProfile = singleProfile
            )
        }

        // Smart acoustic syllable alignment when AUTO mode + platform bridge is available and span <= 25s
        // Runs a SINGLE SegNetV2 forward pass to obtain both syllable cuts and the 8-channel acoustic profile.
        var capturedProfile: SegAcousticProfile? = null
        if (isSmartEngineActive(engineMode)) {
            val startSec = startSample.toDouble() / sampleRate
            val endSec = endSample.toDouble() / sampleRate
            val spanSec = endSec - startSec
            if (spanSec > 0.08 && spanSec <= MAX_NEURAL_ALIGN_SPAN_SEC) {
                val prior = runCatching {
                    SmartSplitPriors.analyze(
                        text = resolvedLabels.joinToString(" "),
                        expectedCount = targetCount,
                        preferredGranularity = "syllable"
                    )
                }.getOrNull()
                val weights = prior?.durationWeights?.takeIf { it.size == targetCount }
                val classes = prior?.acousticClasses?.takeIf { it.size == targetCount }
                val alignResult = runCatching {
                    // Reuse already-decoded mono PCM and slice [start-0.7s, end+0.7s] for long files
                    // to avoid redundant disk reads and bounded JNI marshalling overhead.
                    val padSamples = (sampleRate * 0.70).roundToInt().coerceAtLeast(0)
                    val sliceStart = (startSample - padSamples).coerceAtLeast(0)
                    val sliceEnd = (endSample + padSamples).coerceAtMost(pcm.size)
                    val pcmSlice = if (sliceStart == 0 && sliceEnd == pcm.size) {
                        pcm
                    } else {
                        pcm.copyOfRange(sliceStart, sliceEnd)
                    }
                    val samplesOriginSec = sliceStart.toDouble() / sampleRate.toDouble()
                    AcousticAlignPlatformBridge.alignSplitSegV2(
                        samples = pcmSlice,
                        sampleRate = sampleRate,
                        startSec = startSec,
                        endSec = endSec,
                        unitCount = targetCount,
                        durationWeights = weights,
                        acousticClasses = classes,
                        granularity = "syllable",
                        includeAcousticProfile = wantAcousticProfile,
                        samplesOriginSec = samplesOriginSec
                    )
                }.getOrNull()

                if (wantAcousticProfile && alignResult?.acousticProfile != null) {
                    capturedProfile = alignResult.acousticProfile
                }

                if (alignResult != null && alignResult.unitBoundsSec.size == targetCount) {
                    val sampleBounds = ArrayList<Int>(targetCount + 1)
                    sampleBounds.add(startSample)
                    var valid = true
                    for (idx in 0 until targetCount - 1) {
                        val bSec = alignResult.unitBoundsSec[idx].second
                        if (!bSec.isFinite()) {
                            valid = false
                            break
                        }
                        val remaining = targetCount - 1 - idx
                        val minBound = (sampleBounds.last() + 256).coerceAtMost(endSample)
                        val maxBound = (endSample - 256 * remaining).coerceAtLeast(minBound)
                        val rawSample = (bSec * sampleRate).roundToInt()
                        sampleBounds.add(rawSample.coerceIn(minBound, maxBound))
                    }
                    sampleBounds.add(endSample)
                    if (valid && sampleBounds.size == targetCount + 1 &&
                        (0 until targetCount).all { sampleBounds[it + 1] > sampleBounds[it] }
                    ) {
                        return SyllableSegmentationResult(
                            bounds = (0 until targetCount).map { idx ->
                                Triple(sampleBounds[idx], sampleBounds[idx + 1], resolvedLabels[idx])
                            },
                            acousticProfile = capturedProfile
                        )
                    }
                }
            }
        }

        // Place (targetCount - 1) boundaries at true inter-nuclear valleys!
        val boundarySteps = ArrayList<Int>(targetCount - 1)
        if (candidatePeaks.size >= targetCount) {
            val chosenPeaks = when {
                expectedCountHint == 1 && pauseSeparatedSingleOverridePeaks.size == targetCount ->
                    pauseSeparatedSingleOverridePeaks.sorted()
                candidatePeaks.size == targetCount ->
                    candidatePeaks.sorted()
                strongPeaks.size == targetCount ->
                    strongPeaks.sorted()
                else ->
                    candidatePeaks
                        .sortedByDescending { smoothEnv[it] }
                        .take(targetCount)
                        .sorted()
            }
            for (m in 0 until targetCount - 1) {
                val pLeft = chosenPeaks[m]
                val pRight = chosenPeaks[m + 1]
                val searchFrom = (pLeft + 2).coerceAtMost(pRight)
                val searchTo = (pRight - 2).coerceAtLeast(searchFrom)
                var bestStep = (pLeft + pRight) / 2
                var bestScore = Float.MAX_VALUE
                for (k in searchFrom..searchTo) {
                    val voiceFactor = if (!stepVoiced[k]) 0.65f else 1.0f
                    val score = smoothEnv[k] * voiceFactor
                    if (score < bestScore) {
                        bestScore = score
                        bestStep = k
                    }
                }
                boundarySteps.add(bestStep)
            }
        } else {
            var prevStep = 0
            for (b in 1 until targetCount) {
                val remaining = targetCount - b
                val minAllow = (prevStep + 6).coerceAtMost(numSteps - remaining * 5 - 1).coerceAtLeast(1)
                val maxAllow = (numSteps - remaining * 6).coerceAtLeast(minAllow)
                val expectedStep = (numSteps * b) / targetCount
                val radius = (numSteps / (targetCount * 2)).coerceAtLeast(4)
                val from = (expectedStep - radius).coerceIn(minAllow, maxAllow)
                val to = (expectedStep + radius).coerceIn(from, maxAllow)

                var bestStep = expectedStep.coerceIn(from, to)
                var bestScore = Float.MAX_VALUE
                for (k in from..to) {
                    val voiceFactor = if (!stepVoiced[k]) 0.68f else 1.0f
                    val score = smoothEnv[k] * voiceFactor
                    if (score < bestScore) {
                        bestScore = score
                        bestStep = k
                    }
                }
                boundarySteps.add(bestStep)
                prevStep = bestStep
            }
        }

        val sampleBounds = ArrayList<Int>(targetCount + 1)
        sampleBounds.add(startSample)
        boundarySteps.forEachIndexed { idx, bStep ->
            val remaining = targetCount - 1 - idx
            val minBound = (sampleBounds.last() + 256).coerceAtMost(endSample)
            val maxBound = (endSample - 256 * remaining).coerceAtLeast(minBound)
            sampleBounds.add((startSample + bStep * step).coerceIn(minBound, maxBound))
        }
        sampleBounds.add(endSample)

        return SyllableSegmentationResult(
            bounds = (0 until targetCount).map { idx ->
                Triple(sampleBounds[idx], sampleBounds[idx + 1], resolvedLabels[idx])
            },
            acousticProfile = capturedProfile
        )
    }

    /**
     * Pitch-synchronous glottal pulse detection for standard Praat-compatible
     * Jitter (local, %) and Shimmer (local, %).
     * Strictly locked to [RawFieldPcm] so auxiliary denoised copies can never distort perturbation.
     */
    internal fun computePitchSynchronousPerturbation(
        rawPcm: RawFieldPcm,
        startSample: Int,
        endSample: Int,
        meanF0: Float,
        sampleRate: Int
    ): Pair<Float, Float> {
        val pcm = rawPcm.samples
        if (meanF0 <= 40f || endSample - startSample < 2048) return 0f to 0f
        val expectedPeriod = (sampleRate / meanF0).toInt()
        val minPeriodFloor = (sampleRate / 600f).toInt().coerceAtLeast(8)
        val minPeriod = (expectedPeriod * 0.65f).toInt().coerceAtLeast(minPeriodFloor)
        val maxPeriodCap = maxOf(1000, sampleRate / 35)
        val maxPeriod = (expectedPeriod * 1.35f).toInt().coerceIn(minPeriod + 1, maxPeriodCap.coerceAtLeast(minPeriod + 1))

        val span = endSample - startSample
        val steadyStart = startSample + (span * 0.22f).toInt()
        val steadyEnd = startSample + (span * 0.78f).toInt()

        var currentPeakIdx = steadyStart
        var maxInit = -1f
        val initWindow = (steadyStart + maxPeriod).coerceAtMost(steadyEnd)
        for (i in steadyStart until initWindow) {
            if (pcm[i] > maxInit) {
                maxInit = pcm[i]
                currentPeakIdx = i
            }
        }
        val initPrevVal = pcm[(currentPeakIdx - 1).coerceAtLeast(0)]
        val initNextVal = pcm[(currentPeakIdx + 1).coerceAtMost(pcm.size - 1)]
        val initDenom = 2.0 * (2.0 * maxInit - initPrevVal - initNextVal)
        val initDelta = if (abs(initDenom) > 1e-6) ((initNextVal - initPrevVal) / initDenom).coerceIn(-0.5, 0.5) else 0.0
        var currentPeakPos = currentPeakIdx + initDelta

        val periods = mutableListOf<Double>()
        val peakToPeakAmps = mutableListOf<Double>()

        while (currentPeakIdx + maxPeriod < steadyEnd) {
            val searchFrom = currentPeakIdx + minPeriod
            val searchTo = (currentPeakIdx + maxPeriod).coerceAtMost(steadyEnd)
            var nextPeakIdx = -1
            var maxVal = -1f
            for (i in searchFrom..searchTo) {
                if (pcm[i] > maxVal) {
                    maxVal = pcm[i]
                    nextPeakIdx = i
                }
            }
            if (nextPeakIdx == -1 || maxVal < 0.01f) break

            val prevVal = pcm[(nextPeakIdx - 1).coerceAtLeast(0)]
            val nextVal = pcm[(nextPeakIdx + 1).coerceAtMost(pcm.size - 1)]
            val denom = 2.0 * (2.0 * maxVal - prevVal - nextVal)
            val delta = if (abs(denom) > 1e-6) ((nextVal - prevVal) / denom).coerceIn(-0.5, 0.5) else 0.0
            val nextPeakPos = nextPeakIdx + delta

            val periodSamples = nextPeakPos - currentPeakPos
            if (periodSamples in minPeriod.toDouble()..maxPeriod.toDouble()) {
                periods.add(periodSamples)
                var minValley = 0f
                for (i in currentPeakIdx..nextPeakIdx) {
                    if (pcm[i] < minValley) minValley = pcm[i]
                }
                peakToPeakAmps.add((maxVal - minValley).toDouble())
            }
            currentPeakIdx = nextPeakIdx
            currentPeakPos = nextPeakPos
        }

        if (periods.size < 4) return 0f to 0f

        var periodDiffSum = 0.0
        for (i in 0 until periods.size - 1) {
            periodDiffSum += abs(periods[i] - periods[i + 1])
        }
        val meanPeriod = periods.average()
        val jitterLocal = if (meanPeriod > 0) {
            ((periodDiffSum / (periods.size - 1)) / meanPeriod * 100.0).toFloat()
        } else 0f

        var ampDiffSum = 0.0
        for (i in 0 until peakToPeakAmps.size - 1) {
            ampDiffSum += abs(peakToPeakAmps[i] - peakToPeakAmps[i + 1])
        }
        val meanAmp = peakToPeakAmps.average()
        val shimmerLocal = if (meanAmp > 0) {
            ((ampDiffSum / (peakToPeakAmps.size - 1)) / meanAmp * 100.0).toFloat()
        } else 0f

        return jitterLocal.coerceIn(0f, 25f) to shimmerLocal.coerceIn(0f, 35f)
    }

    private data class FormantPeak(
        val freqHz: Int,
        val bandwidthHz: Double,
        val powerDb: Double,
        val prominenceDb: Double
    )

    /**
     * Praat-grade Formant (F1, F2) extraction:
     * 1. Anti-aliased 4:1 Low-pass Decimation from 44,100 Hz to 11,025 Hz (Nyquist = 5,512.5 Hz)
     * 2. Standard Praat 50 Hz Pre-emphasis applied AT the decimated sample rate:
     *    y[n] = x[n] - exp(-2*pi*50/fs)*x[n-1]
     * 3. Multi-frame steady-state vowel nucleus (韵腹) selection within [20%..75%] of the syllable,
     *    weighting high resonant energy and rejecting high-ZCR consonant bursts/fricatives.
     * 4. Levinson-Durbin LPC (order p = 10..11) with corrected inverse filter sign:
     *    A(z) = 1 - sum_{k=1..p} a[k] z^-k
     * 5. Parabolic-interpolated LPC spectral peak extraction with local prominence & 3dB bandwidth,
     *    explicit F0 voice-bar suppression, and physiological frequency ordering (F1 < F2 < F3).
     */
    private fun extractFormantsPraatLPC(
        pcm: RawFieldPcm,
        segStart: Int,
        segEnd: Int,
        sampleRate: Int,
        syllableMeanF0: Float,
        isHighRegister: Boolean,
        isMidRegister: Boolean = false,
        acousticProfile: SegAcousticProfile? = null
    ): Pair<Int, Int> {
        val rawSamples = pcm.samples
        val segLen = segEnd - segStart
        val minSegSamples = (sampleRate * 0.023).roundToInt().coerceAtLeast(256)
        if (segLen < minSegSamples || sampleRate < 8000) return 0 to 0

        // 1. Sample-rate-adaptive anti-aliased resampling/decimation to ~11,025 Hz (female) / ~10,000 Hz (male)
        val targetFs = if (isHighRegister) 11025.0 else 10000.0
        val resampled = FormantTrajectoryAndSpectrogramExtractor.resampleForLpc(
            pcm = rawSamples,
            startIdx = segStart,
            endIdx = segEnd,
            sampleRate = sampleRate,
            targetFs = targetFs
        )
        val decimated = resampled.samples
        val decLen = decimated.size
        val fsLpc = resampled.fsLpc
        val stepSamples = resampled.stepSamples
        if (decLen < 128) return 0 to 0

        // 2. Locate the steady-state vowel nucleus (韵腹) within [20%..75%] of the decimated syllable
        val winLen = (fsLpc * 0.025).roundToInt().coerceIn(128, 512) // ~25.0ms standard Praat formant window
        val hop = (fsLpc * 0.004).roundToInt().coerceAtLeast(16)     // ~4.0ms step
        if (decLen < winLen) return 0 to 0

        val searchFrom = (decLen * 0.20).toInt().coerceIn(0, (decLen - winLen).coerceAtLeast(0))
        val searchTo = (decLen * 0.75).toInt().coerceIn(searchFrom, (decLen - winLen).coerceAtLeast(0))

        val activeNucleusProfile = if (
            FormantTrajectoryAndSpectrogramExtractor.computeNeuralSyllableConfidence(
                profile = acousticProfile,
                startSec = segStart.toDouble() / sampleRate,
                endSec = segEnd.toDouble() / sampleRate
            ) >= 0.25f
        ) acousticProfile else null

        data class NucleusCandidate(val startIdx: Int, val score: Double)
        val candidates = mutableListOf<NucleusCandidate>()

        var pos = searchFrom
        while (pos <= searchTo) {
            var sumSq = 0.0
            var zc = 0
            for (i in 0 until winLen) {
                val s = decimated[pos + i]
                sumSq += s * s
                if (i > 0 && (decimated[pos + i] >= 0.0) != (decimated[pos + i - 1] >= 0.0)) {
                    zc++
                }
            }
            val rms = sqrt(sumSq / winLen)
            val zcrHz = zc.toDouble() * fsLpc / (2.0 * winLen)
            val zcrPenalty = ((zcrHz - 992.0).coerceAtLeast(0.0) / 2205.0).coerceAtMost(0.85)
            var score = rms * (1.0 - zcrPenalty)
            if (activeNucleusProfile != null) {
                val tSec = (segStart + (pos + winLen / 2) * stepSamples) / sampleRate.toDouble()
                val pV = activeNucleusProfile.sample(tSec, SegAcousticProfile.CH_VOWEL)
                val pN = activeNucleusProfile.sample(tSec, SegAcousticProfile.CH_NASAL)
                val nas = activeNucleusProfile.sample(tSec, SegAcousticProfile.CH_NASALITY)
                val oralFactor = (pV * (1.0 - 0.65 * (0.60 * pN + 0.40 * nas))).coerceIn(0.05, 1.0)
                score *= (0.25 + 0.75 * oralFactor)
            }
            candidates.add(NucleusCandidate(pos, score))
            pos += hop
        }

        if (candidates.isEmpty()) {
            candidates.add(NucleusCandidate((decLen - winLen) / 2, 1.0))
        }

        val bestCenter = candidates.maxByOrNull { it.score }!!.startIdx
        val selectedStarts = candidates
            .sortedBy { abs(it.startIdx - bestCenter) }
            .take(5)
            .map { it.startIdx }

        val frameF1s = mutableListOf<Int>()
        val frameF2s = mutableListOf<Int>()

        val preEmphAlpha = exp(-2.0 * Math.PI * 50.0 / fsLpc) // ~0.9719 at 11025 Hz (Praat 50 Hz pre-emphasis)
        val baseOrder = if (isHighRegister) 12 else if (isMidRegister) 12 else 13
        val order = (if (fsLpc > 12500.0) (fsLpc / 1000.0).roundToInt() + 2 else baseOrder)
            .coerceIn(baseOrder, 24)

        var f1FftSize = 512
        while (f1FftSize < winLen) f1FftSize = f1FftSize shl 1
        val f1FftRe = DoubleArray(f1FftSize)
        val f1FftIm = DoubleArray(f1FftSize)

        for (frameStart in selectedStarts) {
            val sig = DoubleArray(winLen)
            for (i in 0 until winLen) {
                val curr = decimated[frameStart + i]
                val prev = decimated[(frameStart + i - 1).coerceAtLeast(0)]
                val pre = curr - preEmphAlpha * prev
                val hamming = 0.54 - 0.46 * cos(2.0 * Math.PI * i / (winLen - 1))
                sig[i] = pre * hamming
            }

            val r = DoubleArray(order + 1)
            for (lag in 0..order) {
                var sum = 0.0
                for (i in 0 until winLen - lag) {
                    sum += sig[i] * sig[i + lag]
                }
                r[lag] = sum * (0.996).pow(lag.toDouble())
            }
            if (r[0] <= 1e-10) continue

            // Levinson-Durbin recursion for predictor coefficients a[1..order]
            // where the inverse filter is A(z) = 1 - sum_{k=1..order} a[k] z^-k
            val a = DoubleArray(order + 1)
            val aPrev = DoubleArray(order + 1)
            var error = r[0]

            for (i in 1..order) {
                var lambda = 0.0
                for (j in 1 until i) {
                    lambda += aPrev[j] * r[i - j]
                }
                val k = (r[i] - lambda) / error
                a[i] = k
                for (j in 1 until i) {
                    a[j] = aPrev[j] - k * aPrev[i - j]
                }
                for (j in 1..i) {
                    aPrev[j] = a[j]
                }
                error *= (1.0 - k * k)
                if (error <= 1e-12) break
            }

            // Evaluate correct LPC power spectrum: P(omega) = 1 / |1 - sum_{k=1..order} a[k] e^{-j*omega*k}|^2
            val minFreq = 180
            val maxFreq = minOf(3600, (fsLpc * 0.48).toInt()).coerceAtLeast(minFreq + 40)
            val freqStep = 10
            val numBins = (maxFreq - minFreq) / freqStep + 1
            val envPowerDb = DoubleArray(numBins)

            for (b in 0 until numBins) {
                val freq = minFreq + b * freqStep
                val omega = 2.0 * Math.PI * freq / fsLpc
                var re = 1.0
                var im = 0.0
                for (k in 1..order) {
                    re -= a[k] * cos(omega * k)
                    im += a[k] * sin(omega * k)
                }
                val magSq = (re * re + im * im).coerceAtLeast(1e-10)
                envPowerDb[b] = 10.0 * log10(1.0 / magSq)
            }

            // Extract all true local peaks with parabolic sub-bin interpolation, 3dB bandwidth, and prominence
            val peaks = extractSpectralFormantPeaks(envPowerDb, minFreq, freqStep, numBins)

            val f1Floor = when {
                isHighRegister -> 240
                isMidRegister -> 225
                else -> 215
            }
            val f1Ceil = when {
                isHighRegister -> 1020
                isMidRegister -> 960
                else -> 900
            }

            // Compute narrowband FFT power on the pre-emphasized signal in the F1 region [200..960 Hz]
            // using fast 512-point radix-2 FFT (replacing naive O(F*N) DFT) to prevent strong H1 (F0 voice-bar)
            // from pulling mid-vowel F1 (420..600 Hz) down to ~300 Hz.
            val f1DftMin = 200
            val f1DftMax = 960
            val f1DftStep = 10
            val f1DftBins = (f1DftMax - f1DftMin) / f1DftStep + 1
            val rawDftPower = DoubleArray(f1DftBins)
            val rawVoiceBar = syllableMeanF0 * 1.18f
            val f0VoiceBarLimit = (if (rawVoiceBar.isFinite()) rawVoiceBar.roundToInt() else 220).coerceIn(190, 290)

            java.util.Arrays.fill(f1FftRe, 0.0)
            java.util.Arrays.fill(f1FftIm, 0.0)
            for (n in 0 until winLen) f1FftRe[n] = sig[n]
            fftRadix2InPlace(f1FftRe, f1FftIm, f1FftSize, inverse = false)
            val halfFft = f1FftSize / 2

            var closeBandEnergy = 1e-12
            var closeCount = 0
            var openBandEnergy = 1e-12
            var openCount = 0

            for (b in 0 until f1DftBins) {
                val freq = f1DftMin + b * f1DftStep
                val exactBin = (freq.toDouble() * f1FftSize / fsLpc).coerceIn(0.0, (halfFft - 1).toDouble())
                val b0 = floor(exactBin).toInt().coerceIn(0, halfFft - 1)
                val b1 = (b0 + 1).coerceAtMost(halfFft)
                val frac = exactBin - b0
                val p0 = f1FftRe[b0] * f1FftRe[b0] + f1FftIm[b0] * f1FftIm[b0]
                val p1 = f1FftRe[b1] * f1FftRe[b1] + f1FftIm[b1] * f1FftIm[b1]
                val p = p0 * (1.0 - frac) + p1 * frac
                rawDftPower[b] = p
                if (freq in 200..390) {
                    val weight = if (freq <= f0VoiceBarLimit) 0.35 else 1.0
                    closeBandEnergy += p * weight
                    closeCount++
                } else if (freq in 430..920) {
                    openBandEnergy += p
                    openCount++
                }
            }
            val meanClosePower = if (closeCount > 0) closeBandEnergy / closeCount else 1e-12
            val meanOpenPower = if (openCount > 0) openBandEnergy / openCount else 1e-12
            val isMidOrOpenVowel = meanOpenPower > meanClosePower * 0.55

            val f1Candidates = peaks.filter { it.freqHz in f1Floor..f1Ceil && it.bandwidthHz <= 620.0 }
            val f1 = if (isMidOrOpenVowel) {
                val midOpenLpcCandidates = f1Candidates.filter { it.freqHz in 385..f1Ceil }
                if (midOpenLpcCandidates.isNotEmpty()) {
                    midOpenLpcCandidates.maxByOrNull {
                        it.powerDb + it.prominenceDb * 1.5 - 0.015 * it.bandwidthHz
                    }!!.freqHz
                } else {
                    // When H1 and mid-vowel F1 merge in low-order LPC, locate the peak of the
                    // Gaussian-smoothed harmonic spectrum in [390..f1Ceil] (suppressing H1 <= f0VoiceBarLimit)
                    val sigmaBins = (maxOf(95f, syllableMeanF0 * 0.62f) / f1DftStep).toDouble()
                    var bestFreq = 500
                    var maxSmoothPower = -1.0
                    for (b in 0 until f1DftBins) {
                        val freq = f1DftMin + b * f1DftStep
                        if (freq !in 390..f1Ceil) continue
                        var weightedSum = 0.0
                        var weightTotal = 0.0
                        for (k in 0 until f1DftBins) {
                            val kf = f1DftMin + k * f1DftStep
                            if (kf <= f0VoiceBarLimit) continue
                            val dist = (b - k).toDouble() / sigmaBins
                            val w = exp(-0.5 * dist * dist)
                            weightedSum += rawDftPower[k] * w
                            weightTotal += w
                        }
                        val smoothP = if (weightTotal > 0.0) weightedSum / weightTotal else 0.0
                        if (smoothP > maxSmoothPower) {
                            maxSmoothPower = smoothP
                            bestFreq = freq
                        }
                    }
                    bestFreq
                }
            } else {
                val closeLpcCandidates = f1Candidates.filter { it.freqHz in f1Floor..410 }.ifEmpty { f1Candidates }
                if (closeLpcCandidates.isNotEmpty()) {
                    closeLpcCandidates.maxByOrNull {
                        it.powerDb + it.prominenceDb * 1.5 - 0.015 * it.bandwidthHz
                    }!!.freqHz
                } else {
                    300
                }
            }

            // Physiological vocal-tract triangle constraint for F2:
            val f2Min = maxOf(if (isHighRegister) 740 else 680, f1 + 220)
            val vocalTractF2Max = (2800 - ((f1 - 260).coerceAtLeast(0) * 1.35).toInt())
                .coerceIn(1550, if (isHighRegister) 2850 else 2650)

            val f2Candidates = peaks.filter {
                it.freqHz in f2Min..vocalTractF2Max && it.bandwidthHz <= 780.0
            }

            val f2 = if (f2Candidates.isNotEmpty()) {
                val maxCandPower = f2Candidates.maxOf { it.powerDb }
                // Formants are ordered by frequency (F1 < F2 < F3).
                // Adapt primary F2 ceiling by vocal register so female front vowels [y, e, ɛ] (2200..2480 Hz)
                // are not artificially capped at male 2150 Hz.
                val f2PrimaryCeil = when {
                    isHighRegister -> 2480
                    isMidRegister -> 2320
                    else -> 2180
                }
                val primaryF2Pool = f2Candidates.filter {
                    it.freqHz <= f2PrimaryCeil && it.prominenceDb >= 1.2 && it.powerDb >= maxCandPower - 14.0
                }.ifEmpty { f2Candidates }

                primaryF2Pool.maxByOrNull { peak ->
                    peak.powerDb + peak.prominenceDb * 1.6 - 0.012 * peak.bandwidthHz
                }!!.freqHz
            } else {
                findShoulderFrequency(envPowerDb, minFreq, freqStep, numBins, f2Min, vocalTractF2Max)
            }

            frameF1s.add(f1)
            frameF2s.add(f2)
        }

        if (frameF1s.isEmpty() || frameF2s.isEmpty()) return 0 to 0
        val medianF1 = frameF1s.sorted()[frameF1s.size / 2]
        val medianF2 = frameF2s.sorted()[frameF2s.size / 2]
        return medianF1 to medianF2
    }

    /**
     * Extracts all local peaks from the LPC log-power spectrum, computing parabolic-interpolated
     * center frequency, -3 dB bandwidth, and local prominence above adjacent valleys.
     */
    private fun extractSpectralFormantPeaks(
        envPowerDb: DoubleArray,
        minFreq: Int,
        freqStep: Int,
        numBins: Int
    ): List<FormantPeak> {
        val peaks = mutableListOf<FormantPeak>()
        for (b in 1 until numBins - 1) {
            if (envPowerDb[b] > envPowerDb[b - 1] && envPowerDb[b] > envPowerDb[b + 1]) {
                val y1 = envPowerDb[b - 1]
                val y2 = envPowerDb[b]
                val y3 = envPowerDb[b + 1]
                val denom = 2.0 * (2.0 * y2 - y1 - y3)
                val delta = if (denom.isFinite() && abs(denom) > 1e-6) {
                    val rawD = (y1 - y3) / denom
                    if (rawD.isFinite()) rawD.coerceIn(-0.5, 0.5) else 0.0
                } else 0.0
                val rawExactFreq = minFreq + (b + delta) * freqStep
                val exactFreq = if (rawExactFreq.isFinite()) rawExactFreq.roundToInt() else (minFreq + b * freqStep)

                // Walk left and right to find -3 dB points and local valleys
                var leftBin = b
                var leftMinDb = y2
                var left3dB = -1.0
                while (leftBin > 0 && envPowerDb[leftBin - 1] <= envPowerDb[leftBin]) {
                    leftBin--
                    if (envPowerDb[leftBin] < leftMinDb) leftMinDb = envPowerDb[leftBin]
                    if (left3dB < 0.0 && y2 - envPowerDb[leftBin] >= 3.0) {
                        left3dB = (minFreq + leftBin * freqStep).toDouble()
                    }
                }
                if (left3dB < 0.0) left3dB = (minFreq + leftBin * freqStep).toDouble()

                var rightBin = b
                var rightMinDb = y2
                var right3dB = -1.0
                while (rightBin < numBins - 1 && envPowerDb[rightBin + 1] <= envPowerDb[rightBin]) {
                    rightBin++
                    if (envPowerDb[rightBin] < rightMinDb) rightMinDb = envPowerDb[rightBin]
                    if (right3dB < 0.0 && y2 - envPowerDb[rightBin] >= 3.0) {
                        right3dB = (minFreq + rightBin * freqStep).toDouble()
                    }
                }
                if (right3dB < 0.0) right3dB = (minFreq + rightBin * freqStep).toDouble()

                val bw = (right3dB - left3dB).coerceAtLeast(40.0)
                val prominence = y2 - maxOf(leftMinDb, rightMinDb)
                peaks.add(FormantPeak(exactFreq, bw, y2, prominence))
            }
        }
        return peaks
    }

    /**
     * Finds the strongest convex shoulder (minimum of 2nd derivative d2P/df2 < 0) when two close
     * formants (such as F1 and F2 in back rounded vowels [u, o]) merge into a single spectral hump.
     */
    private fun findShoulderFrequency(
        envPowerDb: DoubleArray,
        minFreq: Int,
        freqStep: Int,
        numBins: Int,
        searchMinHz: Int,
        searchMaxHz: Int
    ): Int {
        var bestFreq = (searchMinHz + searchMaxHz) / 2
        var minSecondDeriv = Double.MAX_VALUE
        for (b in 2 until numBins - 2) {
            val f = minFreq + b * freqStep
            if (f !in searchMinHz..searchMaxHz) continue
            val d2 = envPowerDb[b + 1] - 2.0 * envPowerDb[b] + envPowerDb[b - 1]
            if (d2 < minSecondDeriv) {
                minSecondDeriv = d2
                bestFreq = f
            }
        }
        return bestFreq
    }

    /**
     * Computes average DFT power across [minHz..maxHz] for vowel openness verification.
     */
    private fun computeBandPower(
        signal: DoubleArray,
        startIdx: Int,
        length: Int,
        fs: Int,
        minHz: Int,
        maxHz: Int,
        stepHz: Int
    ): Double {
        var totalPower = 0.0
        var count = 0
        var freq = minHz
        while (freq <= maxHz) {
            val omega = 2.0 * Math.PI * freq / fs
            var re = 0.0
            var im = 0.0
            for (n in 0 until length) {
                val w = 0.5 - 0.5 * cos(2.0 * Math.PI * n / (length - 1))
                val s = signal[startIdx + n] * w
                re += s * cos(omega * n)
                im -= s * sin(omega * n)
            }
            totalPower += (re * re + im * im)
            count++
            freq += stepHz
        }
        return if (count > 0) totalPower / count else 0.0
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun loadRawFieldPcm(file: File): RawFieldPcm? {
        return loadWavPcm(file)?.let { RawFieldPcm(it) }
    }

    private fun loadWavPcm(file: File): FloatArray? {
        return try {
            WavPcmDecoder.decodeMonoFloat(file)?.samples
        } catch (e: Exception) {
            Log.e(TAG, "Error loading PCM: ${e.message}")
            null
        }
    }
}
