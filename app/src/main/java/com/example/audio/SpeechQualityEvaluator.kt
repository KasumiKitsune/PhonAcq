package com.example.audio

import com.example.i18n.S
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Fine-grained acoustic sub-cause behind [SpeechQualityReport.primaryStatus].
 * Preserves the canonical 8-value [SpeechQualityReport.primaryStatus] contract while enabling
 * zero-jargon differentiated coaching in [NaturalAudioCoach].
 */
enum class QualitySubReason {
    NONE,
    AMBIENT_STEADY_NOISE,
    TRANSIENT_BUMP_OR_COUGH,
    ONSET_VOWEL_CUT,
    ONSET_FRICATIVE_CUT,
    OFFSET_SONORANT_CUT,
    OFFSET_FRICATIVE_CUT
}

/**
 * Detailed acoustic quality & boundary truncation diagnostic result computed directly from a 16-bit PCM WAV file.
 * Used uniformly across local recording, wireless peer sync (`ingestRemoteRecordedWav`),
 * wireless local pre-check, and multi-take switching (`selectTakeForWord`).
 */
data class SpeechQualityReport(
    val primaryStatus: String,
    val allIssues: List<String>,
    val peakAmplitude: Int,
    val peakDbfs: Float,
    val avgSpeechRms: Float,
    val speechP85Dbfs: Float,
    val noiseFloorDbfs: Float,
    val snrDb: Float,
    val totalDurationMs: Int,
    val activeSpeechDurationMs: Int,
    val onsetMarginMs: Int,
    val offsetMarginMs: Int,
    val clippedSampleCount: Int,
    val flatTopRunCount: Int,
    val qualitySubReason: QualitySubReason = QualitySubReason.NONE,
    val snrReliable: Boolean = true,
    val noiseSpreadDb: Float = 0f,
    val transientEventCount: Int = 0
)

/**
 * Speaker-friendly natural language coaching & investigator technical summary mapper.
 */
data class AudioCoachingMessages(
    val qualityStatus: String,
    val speakerNaturalHint: String?,
    val controllerTechnicalHint: String?
)

object NaturalAudioCoach {

    /**
     * Translates a technical [qualityStatus] into warm, non-jargon spoken guidance for the speaker
     * on 看读端 (and a concise acoustic diagnostic for the investigator on 遥控端).
     *
     * Note: `"嘎裂声"` intentionally produces `null` for [AudioCoachingMessages.speakerNaturalHint]
     * because tonal dialects frequently exhibit natural physiological creaky phonation in low/falling
     * or checked tones; prompting a speaker about creakiness would distort authentic dialect values.
     */
    fun fromStatus(
        qualityStatus: String?,
        recordedByPromptSelfControl: Boolean
    ): AudioCoachingMessages? {
        val status = qualityStatus?.trim().orEmpty()
        if (status.isEmpty() || status == "正常") return null

        return when (status) {
            "削波/过载", "过载/破音" -> AudioCoachingMessages(
                qualityStatus = status,
                speakerNaturalHint = S.quality.coachClipSpeaker,
                controllerTechnicalHint = S.quality.coachClipController
            )

            "音量过低", "声音偏小" -> AudioCoachingMessages(
                qualityStatus = status,
                speakerNaturalHint = S.quality.coachLowSpeaker,
                controllerTechnicalHint = S.quality.coachLowController
            )

            "开头截断" -> AudioCoachingMessages(
                qualityStatus = status,
                speakerNaturalHint = if (recordedByPromptSelfControl) {
                    S.quality.coachOnsetCutSpeakerSelf
                } else {
                    S.quality.coachOnsetCutSpeakerRemote
                },
                controllerTechnicalHint = S.quality.coachOnsetCutController
            )

            "收尾截断" -> AudioCoachingMessages(
                qualityStatus = status,
                speakerNaturalHint = if (recordedByPromptSelfControl) {
                    S.quality.coachOffsetCutSpeakerSelf
                } else {
                    S.quality.coachOffsetCutSpeakerRemote
                },
                controllerTechnicalHint = S.quality.coachOffsetCutController
            )

            "起止截断" -> AudioCoachingMessages(
                qualityStatus = status,
                speakerNaturalHint = if (recordedByPromptSelfControl) {
                    S.quality.coachBothCutSpeakerSelf
                } else {
                    S.quality.coachBothCutSpeakerRemote
                },
                controllerTechnicalHint = S.quality.coachBothCutController
            )

            "极短/空音" -> AudioCoachingMessages(
                qualityStatus = status,
                speakerNaturalHint = S.quality.coachEmptySpeaker,
                controllerTechnicalHint = S.quality.coachEmptyController
            )

            "底噪偏高" -> AudioCoachingMessages(
                qualityStatus = status,
                speakerNaturalHint = S.quality.coachNoiseSpeaker,
                controllerTechnicalHint = S.quality.coachNoiseController
            )

            "嘎裂声" -> AudioCoachingMessages(
                qualityStatus = status,
                speakerNaturalHint = null, // Never disturb speaker for dialectal creakiness
                controllerTechnicalHint = S.quality.coachCreakyController
            )

            else -> null
        }
    }

    /**
     * Fine-grained, zero-jargon coaching overload that leverages [SpeechQualityReport.qualitySubReason]
     * (e.g., distinguishing steady ambient noise vs a single bump/cough, or initial fricative vs vowel cut).
     * Never exposes acoustic jargon to either the speaker or controller prompts, and preserves the
     * `"嘎裂声"` exemption (`speakerNaturalHint = null`).
     */
    fun fromReport(
        report: SpeechQualityReport?,
        recordedByPromptSelfControl: Boolean
    ): AudioCoachingMessages? {
        if (report == null) return null
        val status = report.primaryStatus.trim()
        if (status.isEmpty()) return null

        if (status == "嘎裂声") {
            return AudioCoachingMessages(
                qualityStatus = status,
                speakerNaturalHint = null,
                controllerTechnicalHint = S.quality.coachCreakyController
            )
        }

        if (status == "正常") {
            return if (report.qualitySubReason == QualitySubReason.TRANSIENT_BUMP_OR_COUGH) {
                AudioCoachingMessages(
                    qualityStatus = status,
                    speakerNaturalHint = S.quality.coachTransientBumpSpeaker,
                    controllerTechnicalHint = S.quality.coachTransientBumpController
                )
            } else {
                null
            }
        }

        return when (status) {
            "底噪偏高" -> when (report.qualitySubReason) {
                QualitySubReason.TRANSIENT_BUMP_OR_COUGH -> AudioCoachingMessages(
                    qualityStatus = status,
                    speakerNaturalHint = S.quality.coachTransientBumpSpeaker,
                    controllerTechnicalHint = S.quality.coachTransientBumpController
                )

                QualitySubReason.AMBIENT_STEADY_NOISE -> AudioCoachingMessages(
                    qualityStatus = status,
                    speakerNaturalHint = S.quality.coachAmbientNoiseSpeaker,
                    controllerTechnicalHint = S.quality.coachAmbientNoiseController
                )

                else -> fromStatus(status, recordedByPromptSelfControl)
            }

            "开头截断" -> if (report.qualitySubReason == QualitySubReason.ONSET_FRICATIVE_CUT) {
                AudioCoachingMessages(
                    qualityStatus = status,
                    speakerNaturalHint = if (recordedByPromptSelfControl) {
                        S.quality.coachOnsetFricativeSpeakerSelf
                    } else {
                        S.quality.coachOnsetFricativeSpeakerRemote
                    },
                    controllerTechnicalHint = S.quality.coachOnsetFricativeController
                )
            } else {
                fromStatus(status, recordedByPromptSelfControl)
            }

            "收尾截断" -> if (report.qualitySubReason == QualitySubReason.OFFSET_FRICATIVE_CUT) {
                AudioCoachingMessages(
                    qualityStatus = status,
                    speakerNaturalHint = if (recordedByPromptSelfControl) {
                        S.quality.coachOffsetFricativeSpeakerSelf
                    } else {
                        S.quality.coachOffsetFricativeSpeakerRemote
                    },
                    controllerTechnicalHint = S.quality.coachOffsetFricativeController
                )
            } else {
                fromStatus(status, recordedByPromptSelfControl)
            }

            else -> fromStatus(status, recordedByPromptSelfControl)
        }
    }
}

/**
 * Unified, pure-Kotlin WAV quality and phoneme boundary truncation detector:
 *  - Preserves all classic DSP safeguards (95 Hz 2nd-order Butterworth HPF, `consecSaturatedPairs`
 *    anti-glitch clipping guard, `wallToWallSpeech` protection, `suppressDetachedLowFreqThumps`,
 *    `isStationaryNoiseOnly`, two-tier noise threshold)
 *  - When `AUTO` mode and `VadNetV2` posteriors are available, uses single-pass in-memory PCM
 *    (`pad_ms = 0`) + 100Hz 3-way posteriors (`p_vad`, `p_obstruent`, `p_stop_cl`) to separate steady
 *    noise from transient bumps/coughs, avoid false noise alarms on tight words, and accurately
 *    distinguish healthy voiceless fricative onsets or mechanical button clicks from true truncation.
 */
object SpeechQualityEvaluator {

    private const val QUALITY_CACHE_CAPACITY = 64

    private data class QualityCacheKey(
        val canonicalPath: String,
        val lastModified: Long,
        val length: Long,
        val engineMode: AcousticEngineMode,
        val lowVolumeThresholdBits: Int,
        val smartEngineActive: Boolean
    )

    private val reportCache: MutableMap<QualityCacheKey, SpeechQualityReport> =
        Collections.synchronizedMap(
            object : LinkedHashMap<QualityCacheKey, SpeechQualityReport>(
                QUALITY_CACHE_CAPACITY + 16,
                0.75f,
                true
            ) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<QualityCacheKey, SpeechQualityReport>?
                ): Boolean = size > QUALITY_CACHE_CAPACITY
            }
        )

    internal val cacheHitsForTest = AtomicInteger(0)
    internal val cacheMissesForTest = AtomicInteger(0)

    internal fun clearCache() {
        reportCache.clear()
        cacheHitsForTest.set(0)
        cacheMissesForTest.set(0)
    }

    internal fun cacheSize(): Int = reportCache.size

    /**
     * Returns true if [status] represents an objective capture defect that should pause
     * press-and-hold auto-advance when `holdOnQualityIssue` is enabled.
     * Note: `"嘎裂声"` is intentionally excluded so dialectal creaky tones do not interrupt flow.
     */
    fun isBlockingForAutoAdvance(status: String?): Boolean {
        return when (status) {
            "削波/过载",
            "过载/破音",
            "开头截断",
            "收尾截断",
            "起止截断",
            "极短/空音",
            "音量过低",
            "底噪偏高" -> true
            else -> false
        }
    }

    fun evaluate(
        wavFile: File,
        lowVolumeRmsThreshold: Float = 250f,
        engineMode: AcousticEngineMode = AcousticAnalyzer.defaultEngineMode
    ): SpeechQualityReport {
        if (!wavFile.isFile || wavFile.length() <= 44L) {
            return emptyReport("极短/空音")
        }

        val smartActive = AcousticAnalyzer.isSmartEngineActive(engineMode)
        val canonical = runCatching { wavFile.canonicalPath }.getOrElse { wavFile.absolutePath }
        val cacheKey = QualityCacheKey(
            canonicalPath = canonical,
            lastModified = wavFile.lastModified(),
            length = wavFile.length(),
            engineMode = engineMode,
            lowVolumeThresholdBits = lowVolumeRmsThreshold.toBits(),
            smartEngineActive = smartActive
        )

        reportCache[cacheKey]?.let { cached ->
            cacheHitsForTest.incrementAndGet()
            return cached
        }
        cacheMissesForTest.incrementAndGet()

        val header = WavPcmDecoder.readHeader(wavFile)
            ?: return emptyReport("极短/空音")
        if (!header.isSupportedPcmOrFloat || header.totalFrames < 2L) {
            return emptyReport("极短/空音")
        }

        val sampleRate = header.sampleRate.coerceIn(8000, 192000)
        val headerDurationMs = ((header.totalFrames * 1000L) / sampleRate.toLong())
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

        val report = if (headerDurationMs > 25_000) {
            // Long recording (>25s): chunked 64 KB streaming scan across the entire file to avoid OOM
            // and eliminate false-positive offset truncation from the legacy 2.4 MB read cap.
            evaluateLongWavStreaming(
                wavFile = wavFile,
                header = header,
                sampleRate = sampleRate,
                lowVolumeRmsThreshold = lowVolumeRmsThreshold
            ) ?: return emptyReport("极短/空音")
        } else {
            val decoded = WavPcmDecoder.decodeMonoFloat(wavFile)
                ?: return emptyReport("极短/空音")
            val pcmFloat = decoded.samples
            if (pcmFloat.isEmpty()) return emptyReport("极短/空音")

            val samples = ShortArray(pcmFloat.size) { i ->
                (pcmFloat[i] * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()
            }
            val totalDurationMs = ((samples.size * 1000L) / sampleRate).toInt()
            val posteriors = if (totalDurationMs in 220..25_000 && smartActive) {
                runCatching {
                    AcousticAlignPlatformBridge.extractVadPosteriorsV2(pcmFloat, sampleRate)
                }.getOrNull()
            } else {
                null
            }

            evaluatePcmInternal(
                samples = samples,
                sampleRate = sampleRate,
                lowVolumeRmsThreshold = lowVolumeRmsThreshold,
                posteriors = posteriors,
                useNeural = posteriors != null
            )
        }

        reportCache[cacheKey] = report
        return report
    }

    /**
     * Pure-Kotlin PCM evaluation entry point used by unit tests to exercise synthetic
     * [NeuralVadPosteriors] tracks without requiring native JNI libraries.
     */
    internal fun evaluateWithPosteriors(
        samples: ShortArray,
        sampleRate: Int,
        lowVolumeRmsThreshold: Float = 250f,
        posteriors: NeuralVadPosteriors?,
        useNeural: Boolean = posteriors != null
    ): SpeechQualityReport {
        val sr = sampleRate.coerceIn(8000, 192000)
        if (samples.isEmpty()) return emptyReport("极短/空音")
        return evaluatePcmInternal(
            samples = samples,
            sampleRate = sr,
            lowVolumeRmsThreshold = lowVolumeRmsThreshold,
            posteriors = posteriors,
            useNeural = useNeural && posteriors != null
        )
    }

    private fun evaluatePcmInternal(
        samples: ShortArray,
        sampleRate: Int,
        lowVolumeRmsThreshold: Float,
        posteriors: NeuralVadPosteriors?,
        useNeural: Boolean
    ): SpeechQualityReport {
        val totalDurationMs = ((samples.size * 1000L) / sampleRate).toInt()

        // 1. Sample-level peak, saturation, and hardware hard-limiter flat-top scan
        var maxAbsSample = 0
        var clippedSamples = 0
        var consecSaturatedPairs = 0
        var flatTopRuns = 0
        var currentFlatRun = 1

        for (i in samples.indices) {
            val v = samples[i].toInt()
            val absV = abs(v)
            if (absV > maxAbsSample) maxAbsSample = absV
            if (absV >= 32500) {
                clippedSamples++
            }
            if (i > 0) {
                val prev = samples[i - 1].toInt()
                val sameSign = (v > 0 && prev > 0) || (v < 0 && prev < 0)
                if (absV >= 32600 && abs(prev) >= 32600 && sameSign) {
                    consecSaturatedPairs++
                }
                // Detect sustained flat-topping near full scale or hardware limiter ceiling (>= -0.9 dBFS)
                if (absV >= 29500 && abs(v - prev) <= 2 && sameSign) {
                    currentFlatRun++
                    if (currentFlatRun == 3) {
                        flatTopRuns++
                    }
                } else {
                    currentFlatRun = 1
                }
            }
        }

        // Ignore isolated 1-sample ADC/switch pops; require sustained saturation or flat-top runs
        val isClipped = clippedSamples >= 8 || flatTopRuns >= 2 || consecSaturatedPairs >= 2
        val peakDbfs = amplitudeToDbfs(maxAbsSample.toFloat())
        if (totalDurationMs < 220) {
            val status = if (isClipped) "削波/过载" else "极短/空音"
            return SpeechQualityReport(
                primaryStatus = status,
                allIssues = listOf(status),
                peakAmplitude = maxAbsSample,
                peakDbfs = peakDbfs,
                avgSpeechRms = 0f,
                speechP85Dbfs = -60f,
                noiseFloorDbfs = -60f,
                snrDb = 0f,
                totalDurationMs = totalDurationMs,
                activeSpeechDurationMs = 0,
                onsetMarginMs = 0,
                offsetMarginMs = 0,
                clippedSampleCount = clippedSamples,
                flatTopRunCount = flatTopRuns
            )
        }

        // 2. 2nd-order 95 Hz Butterworth high-pass filter before frame feature extraction:
        // removes DC bias, 50/60 Hz mains hum, and handheld 20-55 Hz button-press thumps (-18 dB @ 35 Hz)
        val hpSamples = applyButterworthHighPass95Hz(samples, sampleRate)

        // 2B. Short-time 10ms window / 5ms hop multi-feature extraction
        val winLen = ((sampleRate * 10) / 1000).coerceAtLeast(80)
        val hopLen = ((sampleRate * 5) / 1000).coerceAtLeast(40)
        val numFrames = if (samples.size >= winLen) {
            1 + (samples.size - winLen) / hopLen
        } else {
            1
        }

        val frameRms = FloatArray(numFrames)
        val frameDbfs = FloatArray(numFrames)
        val frameHfDbfs = FloatArray(numFrames)
        val frameZcrPerMs = FloatArray(numFrames)
        val frameDurationMs = (winLen * 1000f) / sampleRate

        var peakFrameDbfs = -90f
        var peakHfDbfs = -90f

        for (f in 0 until numFrames) {
            val start = f * hopLen
            val end = min(samples.size, start + winLen)
            val count = (end - start).coerceAtLeast(1)

            var sqSum = 0.0
            var hfSqSum = 0.0
            var zeroCrossings = 0
            var prevCentered = hpSamples[start]

            for (i in start until end) {
                val centered = hpSamples[i]
                sqSum += centered.toDouble() * centered.toDouble()

                val preEmph = if (i == start) {
                    val prevRaw = if (start > 0) hpSamples[start - 1] else centered
                    centered - 0.97f * prevRaw
                } else {
                    centered - 0.97f * prevCentered
                }
                hfSqSum += preEmph.toDouble() * preEmph.toDouble()

                if (i > start && ((centered >= 0f && prevCentered < 0f) || (centered < 0f && prevCentered >= 0f))) {
                    zeroCrossings++
                }
                prevCentered = centered
            }

            val rms = sqrt(sqSum / count).toFloat()
            val hfRms = sqrt(hfSqSum / count).toFloat()
            val db = amplitudeToDbfs(rms)
            val hfDb = amplitudeToDbfs(hfRms)

            frameRms[f] = rms
            frameDbfs[f] = db
            frameHfDbfs[f] = hfDb
            frameZcrPerMs[f] = zeroCrossings / frameDurationMs.coerceAtLeast(1f)

            if (db > peakFrameDbfs) peakFrameDbfs = db
            if (hfDb > peakHfDbfs) peakHfDbfs = hfDb
        }

        // 3. Initial 10th-percentile noise floor (without -28 dBFS artificial cap) & dynamic range
        val sortedDb = frameDbfs.copyOf().apply { sort() }
        val sortedHfDb = frameHfDbfs.copyOf().apply { sort() }
        val sortedZcr = frameZcrPerMs.copyOf().apply { sort() }
        val p10Index = ((numFrames - 1) * 0.10f).toInt().coerceIn(0, numFrames - 1)
        val p20Index = ((numFrames - 1) * 0.20f).toInt().coerceIn(0, numFrames - 1)
        val p95Index = ((numFrames - 1) * 0.95f).toInt().coerceIn(0, numFrames - 1)
        val initNoiseFloorDbfs = sortedDb[p10Index].coerceIn(-78f, -12f)
        val initHfNoiseFloorDbfs = sortedHfDb[p10Index].coerceIn(-80f, -14f)
        val dynamicRangeDb = sortedDb[p95Index] - sortedDb[p20Index]
        val medianZcrPerMs = sortedZcr[numFrames / 2]

        // Detect wall-to-wall continuous speech (both ends truncated, zero silence padding):
        // prevents P10 from treating the speech itself as room noise and falsely reporting "极短/空音".
        val headCheckCount = min(3, numFrames)
        var initHeadMeanDb = 0f
        for (i in 0 until headCheckCount) initHeadMeanDb += frameDbfs[i]
        initHeadMeanDb /= headCheckCount.coerceAtLeast(1)

        val tailCheckCount = min(4, numFrames)
        var initTailMeanDb = 0f
        for (i in (numFrames - tailCheckCount) until numFrames) initTailMeanDb += frameDbfs[i]
        initTailMeanDb /= tailCheckCount.coerceAtLeast(1)

        val wallToWallSpeech = initNoiseFloorDbfs > -36.0f &&
            peakFrameDbfs > -25.0f &&
            initHeadMeanDb > -34.0f &&
            initTailMeanDb > -34.0f &&
            medianZcrPerMs < 4.5f &&
            (dynamicRangeDb >= 4.0f || peakFrameDbfs > -18.0f)

        // 4. Adaptive dual-threshold speech activity mask (vowels/nasals + high-freq voiceless consonants)
        val cleanMask = buildClassicSpeechMask(
            numFrames = numFrames,
            sampleRate = sampleRate,
            hopLen = hopLen,
            frameDbfs = frameDbfs,
            frameHfDbfs = frameHfDbfs,
            frameZcrPerMs = frameZcrPerMs,
            initNoiseFloorDbfs = initNoiseFloorDbfs,
            initHfNoiseFloorDbfs = initHfNoiseFloorDbfs,
            peakFrameDbfs = peakFrameDbfs,
            peakHfDbfs = peakHfDbfs,
            wallToWallSpeech = wallToWallSpeech
        )

        val hopMs = (hopLen * 1000f) / sampleRate
        val winMs = (winLen * 1000f) / sampleRate

        val neuralPosteriors = posteriors?.takeIf { useNeural && it.numFrames > 0 }
        if (neuralPosteriors != null) {
            return evaluateWithNeuralPosteriors(
                hpSamples = hpSamples,
                sampleRate = sampleRate,
                totalDurationMs = totalDurationMs,
                maxAbsSample = maxAbsSample,
                peakDbfs = peakDbfs,
                clippedSamples = clippedSamples,
                flatTopRuns = flatTopRuns,
                isClipped = isClipped,
                lowVolumeRmsThreshold = lowVolumeRmsThreshold,
                numFrames = numFrames,
                hopLen = hopLen,
                winLen = winLen,
                hopMs = hopMs,
                winMs = winMs,
                frameRms = frameRms,
                frameDbfs = frameDbfs,
                peakFrameDbfs = peakFrameDbfs,
                initNoiseFloorDbfs = initNoiseFloorDbfs,
                initHfNoiseFloorDbfs = initHfNoiseFloorDbfs,
                dynamicRangeDb = dynamicRangeDb,
                wallToWallSpeech = wallToWallSpeech,
                cleanMask = cleanMask,
                posteriors = neuralPosteriors
            )
        }

        // Classic DSP path (exact (1).zip logic when CLASSIC mode or native library unavailable)
        return finalizeClassicEvaluation(
            totalDurationMs = totalDurationMs,
            maxAbsSample = maxAbsSample,
            peakDbfs = peakDbfs,
            clippedSamples = clippedSamples,
            flatTopRuns = flatTopRuns,
            isClipped = isClipped,
            lowVolumeRmsThreshold = lowVolumeRmsThreshold,
            numFrames = numFrames,
            hopMs = hopMs,
            winMs = winMs,
            frameRms = frameRms,
            frameDbfs = frameDbfs,
            frameHfDbfs = frameHfDbfs,
            frameZcrPerMs = frameZcrPerMs,
            peakFrameDbfs = peakFrameDbfs,
            peakHfDbfs = peakHfDbfs,
            initNoiseFloorDbfs = initNoiseFloorDbfs,
            initHfNoiseFloorDbfs = initHfNoiseFloorDbfs,
            dynamicRangeDb = dynamicRangeDb,
            wallToWallSpeech = wallToWallSpeech,
            effectiveMask = cleanMask
        )
    }

    private fun evaluateWithNeuralPosteriors(
        hpSamples: FloatArray,
        sampleRate: Int,
        totalDurationMs: Int,
        maxAbsSample: Int,
        peakDbfs: Float,
        clippedSamples: Int,
        flatTopRuns: Int,
        isClipped: Boolean,
        lowVolumeRmsThreshold: Float,
        numFrames: Int,
        hopLen: Int,
        winLen: Int,
        hopMs: Float,
        winMs: Float,
        frameRms: FloatArray,
        frameDbfs: FloatArray,
        peakFrameDbfs: Float,
        initNoiseFloorDbfs: Float,
        initHfNoiseFloorDbfs: Float,
        dynamicRangeDb: Float,
        wallToWallSpeech: Boolean,
        cleanMask: BooleanArray,
        posteriors: NeuralVadPosteriors
    ): SpeechQualityReport {
        val nVad = posteriors.numFrames
        val vadHopMs = posteriors.hopMs.coerceIn(5, 20)
        val hop10 = ((sampleRate * vadHopMs) / 1000).coerceAtLeast(1)
        val win10 = ((sampleRate * 10) / 1000).coerceAtLeast(80)

        // Extract 100Hz frame features aligned 1:1 with VadNetV2 posterior frames
        val rms10 = FloatArray(nVad)
        val dbfs10 = FloatArray(nVad)
        val hfDbfs10 = FloatArray(nVad)
        val crest10 = FloatArray(nVad)

        for (k in 0 until nVad) {
            val start = (k * hop10).coerceAtMost(hpSamples.size - 1)
            val end = min(hpSamples.size, start + win10)
            val count = (end - start).coerceAtLeast(1)

            var sqSum = 0.0
            var hfSqSum = 0.0
            var peakAbs10 = 0f
            var prevCentered = hpSamples[start]

            for (i in start until end) {
                val centered = hpSamples[i]
                val absC = abs(centered)
                if (absC > peakAbs10) peakAbs10 = absC
                sqSum += centered.toDouble() * centered.toDouble()

                val preEmph = if (i == start) {
                    val prevRaw = if (start > 0) hpSamples[start - 1] else centered
                    centered - 0.97f * prevRaw
                } else {
                    centered - 0.97f * prevCentered
                }
                hfSqSum += preEmph.toDouble() * preEmph.toDouble()
                prevCentered = centered
            }

            val rms = sqrt(sqSum / count).toFloat()
            val hfRms = sqrt(hfSqSum / count).toFloat()
            rms10[k] = rms
            dbfs10[k] = amplitudeToDbfs(rms)
            hfDbfs10[k] = amplitudeToDbfs(hfRms)
            crest10[k] = peakAbs10 / rms.coerceAtLeast(1e-3f)
        }

        // Partition 100Hz frames into 4 mutually exclusive sets:
        // 1. S_core: p_vad >= 0.55 and not inside isolated < 30ms (< 3 frames) islands
        val rawCore = BooleanArray(nVad) { k -> posteriors.pVadAt(k) >= 0.55f }
        val isCore = removeShortRuns(rawCore, minFrames = 3)

        // 2. S_prot: (p_vad >= 0.15 || p_obstruent >= 0.12 || p_stop_cl >= 0.25) dilated +-3 frames (+-30ms)
        val seedProt = BooleanArray(nVad) { k ->
            posteriors.pVadAt(k) >= 0.15f ||
                posteriors.pObstruentAt(k) >= 0.12f ||
                posteriors.pStopClAt(k) >= 0.25f
        }
        val dilatedProt = dilateMask(seedProt, radius = 3)
        val isProt = BooleanArray(nVad) { k -> dilatedProt[k] && !isCore[k] }

        // 3. N_raw: not in (S_core U S_prot), excluding hardware cold-start silence (normRms <= 1.5e-4)
        val nRawNonCold = ArrayList<Int>(nVad)
        val nRawNonZero = ArrayList<Int>(nVad)
        for (k in 0 until nVad) {
            if (!isCore[k] && !isProt[k]) {
                if (rms10[k] / 32768f > 1.5e-4f) {
                    nRawNonCold.add(k)
                }
                if (rms10[k] > 0.5f) {
                    nRawNonZero.add(k)
                }
            }
        }
        val rawNoiseIndices = if (nRawNonCold.size >= 8 || nRawNonZero.isEmpty()) nRawNonCold else nRawNonZero

        // Active mask from pad_ms = 0 rawSegments (never inflated by 25ms padding)
        var maxVadProb = 0f
        var maxObsProb = 0f
        for (k in 0 until nVad) {
            val pv = posteriors.pVadAt(k)
            val po = posteriors.pObstruentAt(k)
            if (pv > maxVadProb) maxVadProb = pv
            if (po > maxObsProb) maxObsProb = po
        }

        val effectiveMask = if (posteriors.rawSegments.isNotEmpty()) {
            val neuralMask = BooleanArray(numFrames)
            var anyActive = false
            for (f in 0 until numFrames) {
                val fStartSec = (f * hopLen).toDouble() / sampleRate
                val fEndSec = (f * hopLen + winLen).toDouble() / sampleRate
                for (seg in posteriors.rawSegments) {
                    if (seg.startSec.isFinite() && seg.endSec.isFinite() &&
                        seg.endSec > seg.startSec &&
                        fEndSec > seg.startSec && fStartSec < seg.endSec
                    ) {
                        neuralMask[f] = true
                        anyActive = true
                        break
                    }
                }
            }
            if (anyActive) neuralMask else cleanMask
        } else if (!wallToWallSpeech &&
            ((maxVadProb < 0.35f && maxObsProb < 0.35f) ||
                peakFrameDbfs < -34.0f ||
                (peakFrameDbfs - initNoiseFloorDbfs) < 14.0f)
        ) {
            BooleanArray(numFrames)
        } else {
            cleanMask
        }

        var firstSpeechFrame = -1
        var lastSpeechFrame = -1
        var activeFrameCount = 0
        val activeDbList = ArrayList<Float>(numFrames)
        var activeRmsSum = 0.0
        for (f in 0 until numFrames) {
            if (effectiveMask[f]) {
                if (firstSpeechFrame < 0) firstSpeechFrame = f
                lastSpeechFrame = f
                activeFrameCount++
                activeDbList.add(frameDbfs[f])
                activeRmsSum += frameRms[f]
            }
        }
        activeDbList.sort()

        val coreDbList = ArrayList<Float>(nVad)
        for (k in 0 until nVad) {
            if (isCore[k]) coreDbList.add(dbfs10[k])
        }
        coreDbList.sort()

        val speechP85Dbfs = when {
            coreDbList.isNotEmpty() -> percentileSorted(coreDbList, 0.85f)
            activeDbList.isNotEmpty() -> percentileSorted(activeDbList, 0.85f)
            else -> peakFrameDbfs
        }
        val avgSpeechRms = if (activeFrameCount > 0) {
            (activeRmsSum / activeFrameCount).toFloat()
        } else {
            frameRms.average().toFloat()
        }

        // 4. Separate transient outliers N_trans from steady background N_steady using Median + MAD + Crest Factor
        val isTransient = BooleanArray(nVad)
        if (rawNoiseIndices.size >= 4) {
            val rawDbSorted = rawNoiseIndices.map { dbfs10[it] }.sorted()
            val medianNoiseDb = percentileSorted(rawDbSorted, 0.50f)
            val devsSorted = rawNoiseIndices.map { abs(dbfs10[it] - medianNoiseDb) }.sorted()
            val sigmaMad = 1.4826f * percentileSorted(devsSorted, 0.50f)
            val outlierThreshDb = maxOf(
                medianNoiseDb + 3.5f * maxOf(sigmaMad, 1.5f),
                medianNoiseDb + 9.0f
            )

            val rawCrestSorted = rawNoiseIndices.map { crest10[it] }.sorted()
            val medianCrest = percentileSorted(rawCrestSorted, 0.50f)
            val crestThresh = maxOf(medianCrest * 2.2f, 6.5f)

            val crestCand = BooleanArray(nVad)
            for (k in rawNoiseIndices) {
                if (dbfs10[k] > outlierThreshDb) {
                    isTransient[k] = true
                } else if (crest10[k] > crestThresh && dbfs10[k] > medianNoiseDb + 5.0f) {
                    crestCand[k] = true
                }
            }
            // Mark short (< 180ms = < 18 frames) crest-factor spikes as transient
            var idx = 0
            while (idx < nVad) {
                if (crestCand[idx]) {
                    val start = idx
                    while (idx < nVad && crestCand[idx]) idx++
                    if (idx - start < 18) {
                        for (j in start until idx) isTransient[j] = true
                    }
                } else {
                    idx++
                }
            }
        }

        val steadyNoiseIndices = ArrayList<Int>(rawNoiseIndices.size)
        val transientIndices = ArrayList<Int>(rawNoiseIndices.size)
        for (k in rawNoiseIndices) {
            if (isTransient[k]) transientIndices.add(k) else steadyNoiseIndices.add(k)
        }

        val snrReliable: Boolean
        val noiseFloorDbfs: Float
        val hfNoiseFloorDbfs: Float
        val noiseSpreadDb: Float
        if (wallToWallSpeech) {
            snrReliable = false
            noiseFloorDbfs = -55.0f
            hfNoiseFloorDbfs = -58.0f
            noiseSpreadDb = 0f
        } else if (steadyNoiseIndices.size >= 8) {
            snrReliable = true
            val steadyDbSorted = steadyNoiseIndices.map { dbfs10[it] }.sorted()
            val steadyHfSorted = steadyNoiseIndices.map { hfDbfs10[it] }.sorted()
            noiseFloorDbfs = percentileSorted(steadyDbSorted, 0.50f).coerceIn(-78f, -12f)
            noiseSpreadDb = (percentileSorted(steadyDbSorted, 0.85f) - percentileSorted(steadyDbSorted, 0.15f))
                .coerceAtLeast(0f)
            hfNoiseFloorDbfs = percentileSorted(steadyHfSorted, 0.50f).coerceIn(-80f, -14f)
        } else {
            snrReliable = false
            noiseSpreadDb = 0f
            val gnf = posteriors.globalNoiseFloorDb
            noiseFloorDbfs = if (gnf.isFinite() && gnf > -99.0) {
                gnf.toFloat().coerceIn(-78f, -12f)
            } else {
                initNoiseFloorDbfs
            }
            hfNoiseFloorDbfs = initHfNoiseFloorDbfs
        }

        val snrDb = (speechP85Dbfs - noiseFloorDbfs).coerceAtLeast(0f)

        // Group N_trans into transient interference bursts (ignoring brief <= 20ms mechanical edge clicks)
        var transientEventCount = 0
        var highEnergyTransientMs = 0
        if (transientIndices.isNotEmpty()) {
            val bursts = ArrayList<MutableList<Int>>()
            for (k in transientIndices) {
                val lastBurst = bursts.lastOrNull()
                if (lastBurst != null && k - lastBurst.last() <= 2) {
                    lastBurst.add(k)
                } else {
                    bursts.add(mutableListOf(k))
                }
            }
            for (burst in bursts) {
                val firstK = burst.first()
                val lastK = burst.last()
                val isIgnorableEdgeClick = (firstK <= 1 && lastK <= 1) ||
                    (firstK >= nVad - 2 && lastK == nVad - 1)
                if (isIgnorableEdgeClick) continue

                val burstPeakDb = burst.maxOf { dbfs10[it] }
                if (burstPeakDb >= speechP85Dbfs - 12.0f) {
                    transientEventCount++
                    highEnergyTransientMs += burst.size * vadHopMs
                }
            }
        }
        val hasTransientInterference = transientEventCount > 0 && highEnergyTransientMs in 10..350

        // Compute margins directly from pad_ms = 0 rawSegments when available, else from effectiveMask
        val activeSpeechDurationMs: Int
        val onsetMarginMs: Int
        val offsetMarginMs: Int
        if (posteriors.rawSegments.isNotEmpty() && firstSpeechFrame >= 0) {
            val validSegs = posteriors.rawSegments.filter {
                it.startSec.isFinite() && it.endSec.isFinite() && it.endSec > it.startSec
            }
            if (validSegs.isNotEmpty()) {
                val startMs = (validSegs.minOf { it.startSec } * 1000.0).toInt().coerceIn(0, totalDurationMs)
                val endMs = (validSegs.maxOf { it.endSec } * 1000.0).toInt().coerceIn(0, totalDurationMs)
                activeSpeechDurationMs = (endMs - startMs).coerceAtLeast(0)
                onsetMarginMs = startMs
                offsetMarginMs = (totalDurationMs - endMs).coerceAtLeast(0)
            } else {
                activeSpeechDurationMs = 0
                onsetMarginMs = totalDurationMs
                offsetMarginMs = 0
            }
        } else if (firstSpeechFrame >= 0 && lastSpeechFrame >= firstSpeechFrame) {
            activeSpeechDurationMs = ((lastSpeechFrame - firstSpeechFrame) * hopMs + winMs).toInt()
            onsetMarginMs = (firstSpeechFrame * hopMs).toInt()
            val offsetEndMs = lastSpeechFrame * hopMs + winMs
            offsetMarginMs = (totalDurationMs - offsetEndMs).toInt().coerceAtLeast(0)
        } else {
            activeSpeechDurationMs = 0
            onsetMarginMs = totalDurationMs
            offsetMarginMs = 0
        }

        // 5. Boundary truncation evaluation using 100Hz posteriors + envelope slope
        var isOnsetTruncated = false
        var onsetSubReason = QualitySubReason.NONE
        var isOffsetTruncated = false
        var offsetSubReason = QualitySubReason.NONE

        if (activeSpeechDurationMs >= 80 && nVad >= 4) {
            // 5A. Onset truncation
            if (onsetMarginMs <= 20) {
                val pVad0 = posteriors.pVadAt(0)
                val pObs0 = posteriors.pObstruentAt(0)
                val maxVad02 = maxOf(pVad0, posteriors.pVadAt(1), posteriors.pVadAt(2))
                val maxObs02 = maxOf(pObs0, posteriors.pObstruentAt(1), posteriors.pObstruentAt(2))

                // Rule 1: Exclude mechanical button press transient (no speech/obstruent posteriors in 0..30ms)
                val isEdgeButtonClick = maxVad02 < 0.20f && maxObs02 < 0.15f
                if (!isEdgeButtonClick && isConnectedFromStartToSpeech(posteriors, isCore)) {
                    // Rule 2: Vowel / voiced onset cut
                    val onsetVowelCut = pVad0 >= 0.55f && dbfs10[0] >= (speechP85Dbfs - 14.0f)
                    if (onsetVowelCut) {
                        isOnsetTruncated = true
                        onsetSubReason = QualitySubReason.ONSET_VOWEL_CUT
                    } else {
                        // Rule 3: Fricative / aspirate onset cut vs healthy [s, ɕ, f] onset ramp
                        val fricPeak = computeOnsetFricativePeak(posteriors, hfDbfs10)
                        val fricHotFloor = maxOf(hfNoiseFloorDbfs + 12.0f, fricPeak - 6.0f)
                        val onsetFricCut = pObs0 >= 0.45f && hfDbfs10[0] >= fricHotFloor
                        if (onsetFricCut) {
                            isOnsetTruncated = true
                            onsetSubReason = QualitySubReason.ONSET_FRICATIVE_CUT
                        }
                    }
                }
            }

            // 5B. Offset truncation
            if (offsetMarginMs <= 35) {
                val lastIdx = nVad - 1
                val prevIdx = nVad - 2
                val connectedEnd = isConnectedFromEndToSpeech(posteriors, isCore)
                if (connectedEnd) {
                    val sonorantTailHot = posteriors.pVadAt(lastIdx) >= 0.45f &&
                        dbfs10[lastIdx] >= maxOf(noiseFloorDbfs + 8.5f, speechP85Dbfs - 25.0f, -44.0f)
                    val abruptCliff = posteriors.pVadAt(prevIdx) >= 0.55f &&
                        (dbfs10[prevIdx] - dbfs10[lastIdx]) >= 13.0f &&
                        dbfs10[prevIdx] >= maxOf(noiseFloorDbfs + 13.5f, speechP85Dbfs - 19.0f, -38.0f)
                    val offsetSonorantCut = (offsetMarginMs <= 30 && sonorantTailHot) || abruptCliff

                    val offsetFricCut = offsetMarginMs <= 30 &&
                        posteriors.pObstruentAt(lastIdx) >= 0.40f &&
                        hfDbfs10[lastIdx] >= hfNoiseFloorDbfs + 10.0f

                    if (offsetSonorantCut) {
                        isOffsetTruncated = true
                        offsetSubReason = QualitySubReason.OFFSET_SONORANT_CUT
                    } else if (offsetFricCut) {
                        isOffsetTruncated = true
                        offsetSubReason = QualitySubReason.OFFSET_FRICATIVE_CUT
                    }
                }
            }
        }

        // 6. Ordered multi-issue collection & highest-priority primary status
        val issues = mutableListOf<String>()
        val isStationaryNoiseOnly = !wallToWallSpeech && dynamicRangeDb < 5.0f && snrDb < 6.0f
        val minActiveSpeechMs = if (noiseFloorDbfs > -38.0f && dynamicRangeDb >= 5.5f) 50 else 75

        val isEmptyOrTooShort = totalDurationMs < 240 ||
            activeSpeechDurationMs < minActiveSpeechMs ||
            isStationaryNoiseOnly ||
            ((peakFrameDbfs - noiseFloorDbfs) < 6.5f && maxAbsSample < 950 && !wallToWallSpeech)

        if (isEmptyOrTooShort) {
            issues.add("极短/空音")
        }
        if (isClipped) {
            issues.add("削波/过载")
        }

        var chosenSubReason = QualitySubReason.NONE
        if (!isEmptyOrTooShort) {
            if (isOnsetTruncated && isOffsetTruncated) {
                issues.add("起止截断")
                chosenSubReason = onsetSubReason
            } else if (isOnsetTruncated) {
                issues.add("开头截断")
                chosenSubReason = onsetSubReason
            } else if (isOffsetTruncated) {
                issues.add("收尾截断")
                chosenSubReason = offsetSubReason
            }

            val calibratedCoreMinDb = amplitudeToDbfs(lowVolumeRmsThreshold * 2.45f).coerceIn(-44f, -26f)
            val isTooQuiet = speechP85Dbfs < calibratedCoreMinDb ||
                avgSpeechRms < lowVolumeRmsThreshold * 0.95f ||
                maxAbsSample < (lowVolumeRmsThreshold * 2.1f).toInt()

            val isAmbientHighNoise = if (snrReliable) {
                !wallToWallSpeech && (
                    (noiseFloorDbfs > -45.0f && snrDb < 13.5f) ||
                        (noiseFloorDbfs > -31.0f && snrDb < 18.0f)
                    )
            } else {
                // Tight word without >= 80ms silence: do NOT falsely flag steady noise from P10 contamination;
                // only flag when overall peak barely rises above P10 (< 8 dB).
                !wallToWallSpeech && (peakFrameDbfs - initNoiseFloorDbfs) < 8.0f
            }

            val isHighNoise = isAmbientHighNoise || (!wallToWallSpeech && hasTransientInterference)

            if (isTooQuiet) {
                issues.add("音量过低")
            } else if (isHighNoise) {
                issues.add("底噪偏高")
                if (chosenSubReason == QualitySubReason.NONE) {
                    chosenSubReason = if (isAmbientHighNoise) {
                        QualitySubReason.AMBIENT_STEADY_NOISE
                    } else {
                        QualitySubReason.TRANSIENT_BUMP_OR_COUGH
                    }
                }
            }
        }

        val primary = issues.firstOrNull() ?: "正常"
        if (isEmptyOrTooShort || (isClipped && primary == "削波/过载")) {
            chosenSubReason = QualitySubReason.NONE
        }

        return SpeechQualityReport(
            primaryStatus = primary,
            allIssues = issues,
            peakAmplitude = maxAbsSample,
            peakDbfs = peakDbfs,
            avgSpeechRms = avgSpeechRms,
            speechP85Dbfs = speechP85Dbfs,
            noiseFloorDbfs = noiseFloorDbfs,
            snrDb = snrDb,
            totalDurationMs = totalDurationMs,
            activeSpeechDurationMs = activeSpeechDurationMs,
            onsetMarginMs = onsetMarginMs,
            offsetMarginMs = offsetMarginMs,
            clippedSampleCount = clippedSamples,
            flatTopRunCount = flatTopRuns,
            qualitySubReason = chosenSubReason,
            snrReliable = snrReliable,
            noiseSpreadDb = noiseSpreadDb,
            transientEventCount = transientEventCount
        )
    }

    private fun finalizeClassicEvaluation(
        totalDurationMs: Int,
        maxAbsSample: Int,
        peakDbfs: Float,
        clippedSamples: Int,
        flatTopRuns: Int,
        isClipped: Boolean,
        lowVolumeRmsThreshold: Float,
        numFrames: Int,
        hopMs: Float,
        winMs: Float,
        frameRms: FloatArray,
        frameDbfs: FloatArray,
        frameHfDbfs: FloatArray,
        frameZcrPerMs: FloatArray,
        peakFrameDbfs: Float,
        peakHfDbfs: Float,
        initNoiseFloorDbfs: Float,
        initHfNoiseFloorDbfs: Float,
        dynamicRangeDb: Float,
        wallToWallSpeech: Boolean,
        effectiveMask: BooleanArray
    ): SpeechQualityReport {
        // 4B. Refine room noise floor from verified non-speech frames (!effectiveMask)
        val nonSpeechDb = ArrayList<Float>(numFrames)
        val nonSpeechHfDb = ArrayList<Float>(numFrames)
        for (f in 0 until numFrames) {
            if (!effectiveMask[f]) {
                nonSpeechDb.add(frameDbfs[f])
                nonSpeechHfDb.add(frameHfDbfs[f])
            }
        }
        val noiseFloorDbfs: Float
        val hfNoiseFloorDbfs: Float
        if (wallToWallSpeech) {
            noiseFloorDbfs = -55.0f
            hfNoiseFloorDbfs = -58.0f
        } else if (nonSpeechDb.size >= 6) {
            nonSpeechDb.sort()
            nonSpeechHfDb.sort()
            val nsIdx = ((nonSpeechDb.size - 1) * 0.45f).toInt().coerceIn(0, nonSpeechDb.size - 1)
            noiseFloorDbfs = nonSpeechDb[nsIdx].coerceIn(-78f, -12f)
            hfNoiseFloorDbfs = nonSpeechHfDb[nsIdx].coerceIn(-80f, -14f)
        } else {
            noiseFloorDbfs = initNoiseFloorDbfs
            hfNoiseFloorDbfs = initHfNoiseFloorDbfs
        }

        var firstSpeechFrame = -1
        var lastSpeechFrame = -1
        var activeFrameCount = 0
        val activeDbList = ArrayList<Float>(numFrames)
        var activeRmsSum = 0.0

        for (f in 0 until numFrames) {
            if (effectiveMask[f]) {
                if (firstSpeechFrame < 0) firstSpeechFrame = f
                lastSpeechFrame = f
                activeFrameCount++
                activeDbList.add(frameDbfs[f])
                activeRmsSum += frameRms[f]
            }
        }

        val activeSpeechDurationMs = if (firstSpeechFrame >= 0 && lastSpeechFrame >= firstSpeechFrame) {
            ((lastSpeechFrame - firstSpeechFrame) * hopMs + winMs).toInt()
        } else {
            0
        }

        val onsetMarginMs = if (firstSpeechFrame >= 0) {
            (firstSpeechFrame * hopMs).toInt()
        } else {
            totalDurationMs
        }
        val offsetEndMs = if (lastSpeechFrame >= 0) {
            lastSpeechFrame * hopMs + winMs
        } else {
            0f
        }
        val offsetMarginMs = (totalDurationMs - offsetEndMs).toInt().coerceAtLeast(0)

        activeDbList.sort()
        val speechP85Dbfs = if (activeDbList.isNotEmpty()) {
            val idx85 = ((activeDbList.size - 1) * 0.85f).toInt().coerceIn(0, activeDbList.size - 1)
            activeDbList[idx85]
        } else {
            peakFrameDbfs
        }
        val avgSpeechRms = if (activeFrameCount > 0) {
            (activeRmsSum / activeFrameCount).toFloat()
        } else {
            frameRms.average().toFloat()
        }
        val snrDb = (speechP85Dbfs - noiseFloorDbfs).coerceAtLeast(0f)

        // 5. Boundary Truncation Evaluation
        // 5A. Onset truncation ("开头截断"): speech/fricative is already hot in the very first 20ms
        val headCount = min(3, numFrames)
        var headMaxDb = -90f
        var headMeanDb = 0f
        var headMaxHfDb = -90f
        var headMaxZcr = 0f
        for (i in 0 until headCount) {
            headMeanDb += frameDbfs[i]
            if (frameDbfs[i] > headMaxDb) headMaxDb = frameDbfs[i]
            if (frameHfDbfs[i] > headMaxHfDb) headMaxHfDb = frameHfDbfs[i]
            if (frameZcrPerMs[i] > headMaxZcr) headMaxZcr = frameZcrPerMs[i]
        }
        headMeanDb /= headCount.coerceAtLeast(1)

        val onsetEnergyHot = headMeanDb >= maxOf(noiseFloorDbfs + 11.5f, peakFrameDbfs - 22.0f, -42.5f) ||
            (headMaxDb >= maxOf(noiseFloorDbfs + 14.0f, peakFrameDbfs - 18.0f, -39.0f) && frameDbfs[0] >= noiseFloorDbfs + 9.5f)
        val onsetFricativeHot = headMaxHfDb >= maxOf(hfNoiseFloorDbfs + 12.0f, peakHfDbfs - 18.0f, -41.5f) &&
            headMaxZcr >= 2.1f && frameHfDbfs[0] >= hfNoiseFloorDbfs + 9.5f

        val isOnsetTruncated = activeSpeechDurationMs >= 80 &&
            onsetMarginMs <= 20 &&
            (onsetEnergyHot || onsetFricativeHot)

        // 5B. Offset truncation ("收尾截断"):
        val tailCount = min(4, numFrames)
        var tailMeanDb = 0f
        var tailMaxHfDb = -90f
        var tailMeanZcr = 0f
        for (i in (numFrames - tailCount) until numFrames) {
            tailMeanDb += frameDbfs[i]
            if (frameHfDbfs[i] > tailMaxHfDb) tailMaxHfDb = frameHfDbfs[i]
            tailMeanZcr += frameZcrPerMs[i]
        }
        tailMeanDb /= tailCount.coerceAtLeast(1)
        tailMeanZcr /= tailCount.coerceAtLeast(1)

        val tailSonorantHot = tailMeanDb >= maxOf(noiseFloorDbfs + 8.5f, peakFrameDbfs - 25.0f, -44.0f)
        val tailFricativeHot = tailMaxHfDb >= maxOf(hfNoiseFloorDbfs + 11.0f, peakHfDbfs - 20.0f, -43.0f) &&
            tailMeanZcr >= 2.1f

        var preEndMaxDb = -90f
        val cliffStart = (numFrames - 7).coerceAtLeast(0)
        val cliffEnd = (numFrames - 2).coerceAtLeast(0)
        for (i in cliffStart..cliffEnd) {
            if (frameDbfs[i] > preEndMaxDb) preEndMaxDb = frameDbfs[i]
        }
        val abruptCliffAtEnd = offsetMarginMs <= 35 &&
            preEndMaxDb >= maxOf(noiseFloorDbfs + 13.5f, peakFrameDbfs - 19.0f, -38.0f) &&
            (preEndMaxDb - frameDbfs[numFrames - 1]) >= 13.0f &&
            effectiveMask[cliffEnd]

        val isOffsetTruncated = activeSpeechDurationMs >= 80 &&
            ((offsetMarginMs <= 30 && (tailSonorantHot || tailFricativeHot)) || abruptCliffAtEnd)

        // 6. Ordered multi-issue collection & highest-priority primary status
        val issues = mutableListOf<String>()
        val isStationaryNoiseOnly = !wallToWallSpeech && dynamicRangeDb < 5.0f && snrDb < 6.0f
        val minActiveSpeechMs = if (noiseFloorDbfs > -38.0f && dynamicRangeDb >= 5.5f) 50 else 75

        val isEmptyOrTooShort = totalDurationMs < 240 ||
            activeSpeechDurationMs < minActiveSpeechMs ||
            isStationaryNoiseOnly ||
            ((peakFrameDbfs - noiseFloorDbfs) < 6.5f && maxAbsSample < 950 && !wallToWallSpeech)

        if (isEmptyOrTooShort) {
            issues.add("极短/空音")
        }

        if (isClipped) {
            issues.add("削波/过载")
        }

        if (!isEmptyOrTooShort) {
            if (isOnsetTruncated && isOffsetTruncated) {
                issues.add("起止截断")
            } else if (isOnsetTruncated) {
                issues.add("开头截断")
            } else if (isOffsetTruncated) {
                issues.add("收尾截断")
            }

            val calibratedCoreMinDb = amplitudeToDbfs(lowVolumeRmsThreshold * 2.45f).coerceIn(-44f, -26f)
            val isTooQuiet = speechP85Dbfs < calibratedCoreMinDb ||
                avgSpeechRms < lowVolumeRmsThreshold * 0.95f ||
                maxAbsSample < (lowVolumeRmsThreshold * 2.1f).toInt()
            val isHighNoise = !wallToWallSpeech && (
                (noiseFloorDbfs > -45.0f && snrDb < 13.5f) ||
                    (noiseFloorDbfs > -31.0f && snrDb < 18.0f)
                )

            if (isTooQuiet) {
                issues.add("音量过低")
            } else if (isHighNoise) {
                issues.add("底噪偏高")
            }
        }

        val primary = issues.firstOrNull() ?: "正常"

        return SpeechQualityReport(
            primaryStatus = primary,
            allIssues = issues,
            peakAmplitude = maxAbsSample,
            peakDbfs = peakDbfs,
            avgSpeechRms = avgSpeechRms,
            speechP85Dbfs = speechP85Dbfs,
            noiseFloorDbfs = noiseFloorDbfs,
            snrDb = snrDb,
            totalDurationMs = totalDurationMs,
            activeSpeechDurationMs = activeSpeechDurationMs,
            onsetMarginMs = onsetMarginMs,
            offsetMarginMs = offsetMarginMs,
            clippedSampleCount = clippedSamples,
            flatTopRunCount = flatTopRuns,
            qualitySubReason = QualitySubReason.NONE,
            snrReliable = true,
            noiseSpreadDb = 0f,
            transientEventCount = 0
        )
    }

    private fun applyButterworthHighPass95Hz(samples: ShortArray, sampleRate: Int): FloatArray {
        val hpSamples = FloatArray(samples.size)
        val w0 = 2.0 * PI * 95.0 / sampleRate
        val cosW0 = cos(w0)
        val alpha = sin(w0) / sqrt(2.0)
        val a0 = 1.0 + alpha
        val b0 = ((1.0 + cosW0) * 0.5) / a0
        val b1 = (-(1.0 + cosW0)) / a0
        val b2 = b0
        val a1 = (-2.0 * cosW0) / a0
        val a2 = (1.0 - alpha) / a0
        var x1 = 0.0
        var x2 = 0.0
        var y1 = 0.0
        var y2 = 0.0
        for (i in samples.indices) {
            val x0 = samples[i].toDouble()
            val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            hpSamples[i] = y0.toFloat()
            x2 = x1
            x1 = x0
            y2 = y1
            y1 = y0
        }
        return hpSamples
    }

    private fun buildClassicSpeechMask(
        numFrames: Int,
        sampleRate: Int,
        hopLen: Int,
        frameDbfs: FloatArray,
        frameHfDbfs: FloatArray,
        frameZcrPerMs: FloatArray,
        initNoiseFloorDbfs: Float,
        initHfNoiseFloorDbfs: Float,
        peakFrameDbfs: Float,
        peakHfDbfs: Float,
        wallToWallSpeech: Boolean
    ): BooleanArray {
        val gateMarginDb = when {
            initNoiseFloorDbfs > -38.0f -> 5.0f
            initNoiseFloorDbfs > -46.0f -> 7.0f
            else -> 9.0f
        }
        val widebandGateDb = if (wallToWallSpeech) {
            maxOf(peakFrameDbfs - 26.0f, -45.0f)
        } else {
            maxOf(initNoiseFloorDbfs + gateMarginDb, peakFrameDbfs - 27.0f, -58.0f)
        }
        val fricativeGateDb = maxOf(initHfNoiseFloorDbfs + 10.0f, peakHfDbfs - 22.0f, -54.0f)

        val rawMask = BooleanArray(numFrames)
        for (f in 0 until numFrames) {
            val voicedOrSonorant = frameDbfs[f] >= widebandGateDb
            val voicelessFricative = frameHfDbfs[f] >= fricativeGateDb && frameZcrPerMs[f] in 1.9f..11.5f
            rawMask[f] = voicedOrSonorant || voicelessFricative
        }

        // Suppress isolated single-frame electrical clicks (5ms) in the interior
        val despikedMask = rawMask.copyOf()
        for (f in 1 until numFrames - 1) {
            if (despikedMask[f] && !rawMask[f - 1] && !rawMask[f + 1]) {
                despikedMask[f] = false
            }
        }

        // Morphological closing: bridge short intra-word stop closures (up to 80ms = 16 frames at 5ms hop)
        val closedMask = despikedMask.copyOf()
        val maxBridgeFrames = (80 * 1000 / (hopLen * 1000_000 / sampleRate).coerceAtLeast(1)).coerceIn(4, 20)
        var lastActive = -1
        for (f in 0 until numFrames) {
            if (despikedMask[f]) {
                if (lastActive >= 0 && (f - lastActive) in 2..maxBridgeFrames) {
                    for (k in (lastActive + 1) until f) {
                        closedMask[k] = true
                    }
                }
                lastActive = f
            }
        }

        // Filter out tiny isolated button-tap transients (< 20ms) and detached low-freq mechanical thumps (<= 45ms)
        val cleanMask = filterShortDetachedIslands(closedMask, minFrames = 4)
        suppressDetachedLowFreqThumps(
            mask = cleanMask,
            frameHfDbfs = frameHfDbfs,
            frameZcrPerMs = frameZcrPerMs,
            hfThresholdDb = maxOf(initHfNoiseFloorDbfs + 11.0f, peakHfDbfs - 22.0f, -45.0f)
        )
        return cleanMask
    }

    private fun removeShortRuns(mask: BooleanArray, minFrames: Int): BooleanArray {
        val out = BooleanArray(mask.size)
        var idx = 0
        while (idx < mask.size) {
            if (mask[idx]) {
                val start = idx
                while (idx < mask.size && mask[idx]) idx++
                if (idx - start >= minFrames) {
                    for (j in start until idx) out[j] = true
                }
            } else {
                idx++
            }
        }
        return out
    }

    private fun dilateMask(mask: BooleanArray, radius: Int): BooleanArray {
        val n = mask.size
        val out = BooleanArray(n)
        for (i in 0 until n) {
            if (mask[i]) {
                val lo = (i - radius).coerceAtLeast(0)
                val hi = (i + radius).coerceAtMost(n - 1)
                for (j in lo..hi) out[j] = true
            }
        }
        return out
    }

    private fun percentileSorted(sorted: List<Float>, p: Float): Float {
        if (sorted.isEmpty()) return -90f
        val idx = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)
        return sorted[idx]
    }

    private fun isConnectedFromStartToSpeech(
        posteriors: NeuralVadPosteriors,
        isCore: BooleanArray
    ): Boolean {
        val n = posteriors.numFrames
        var gapFrames = 0
        for (k in 0 until n) {
            if (isCore[k]) return true
            val inactive = posteriors.pVadAt(k) < 0.18f && posteriors.pObstruentAt(k) < 0.15f
            if (inactive) {
                gapFrames++
                if (gapFrames >= 2) return false // >= 20ms silent valley separates onset click from speech
            } else {
                gapFrames = 0
            }
        }
        return false
    }

    private fun isConnectedFromEndToSpeech(
        posteriors: NeuralVadPosteriors,
        isCore: BooleanArray
    ): Boolean {
        val n = posteriors.numFrames
        var gapFrames = 0
        for (k in (n - 1) downTo 0) {
            if (isCore[k]) return true
            val inactive = posteriors.pVadAt(k) < 0.18f && posteriors.pObstruentAt(k) < 0.15f
            if (inactive) {
                gapFrames++
                // Allow single-frame zeroing on the very last frame if n-2 was active speech
                if (gapFrames >= 2) return false
            } else {
                gapFrames = 0
            }
        }
        return false
    }

    private fun computeOnsetFricativePeak(
        posteriors: NeuralVadPosteriors,
        hfDbfs10: FloatArray
    ): Float {
        val limit = min(posteriors.numFrames, 25)
        var peak = -90f
        var foundFric = false
        for (k in 0 until limit) {
            if (posteriors.pObstruentAt(k) >= 0.25f) {
                if (hfDbfs10[k] > peak) peak = hfDbfs10[k]
                foundFric = true
            } else if (foundFric && k >= 3) {
                break
            }
        }
        if (!foundFric) {
            val fallbackEnd = min(posteriors.numFrames, 10)
            for (k in 0 until fallbackEnd) {
                if (hfDbfs10[k] > peak) peak = hfDbfs10[k]
            }
        }
        return peak
    }

    private fun filterShortDetachedIslands(mask: BooleanArray, minFrames: Int): BooleanArray {
        if (mask.isEmpty()) return mask
        val out = mask.copyOf()
        val runs = ArrayList<IntRange>()
        var idx = 0
        while (idx < out.size) {
            if (out[idx]) {
                val start = idx
                while (idx < out.size && out[idx]) idx++
                runs.add(start until idx)
            } else {
                idx++
            }
        }
        if (runs.size <= 1) return out

        val longestLen = runs.maxOf { it.last - it.first + 1 }
        if (longestLen < minFrames) return out

        for (r in runs) {
            val len = r.last - r.first + 1
            if (len < minFrames) {
                for (k in r) out[k] = false
            }
        }
        return out
    }

    private fun suppressDetachedLowFreqThumps(
        mask: BooleanArray,
        frameHfDbfs: FloatArray,
        frameZcrPerMs: FloatArray,
        hfThresholdDb: Float
    ) {
        if (mask.size < 20) return
        val runs = ArrayList<IntRange>()
        var idx = 0
        while (idx < mask.size) {
            if (mask[idx]) {
                val start = idx
                while (idx < mask.size && mask[idx]) idx++
                runs.add(start until idx)
            } else {
                idx++
            }
        }
        if (runs.size < 2) return
        var mainIdx = 0
        var mainLen = 0
        for (i in runs.indices) {
            val len = runs[i].last - runs[i].first + 1
            if (len > mainLen) {
                mainLen = len
                mainIdx = i
            }
        }
        if (mainLen < 12) return
        val mainRun = runs[mainIdx]
        for (i in runs.indices) {
            if (i == mainIdx) continue
            val r = runs[i]
            val rLen = r.last - r.first + 1
            val gap = if (r.last < mainRun.first) (mainRun.first - r.last - 1) else (r.first - mainRun.last - 1)
            if (rLen <= 9 && gap >= 8) {
                var maxHf = -90f
                var zcrSum = 0f
                for (k in r) {
                    if (frameHfDbfs[k] > maxHf) maxHf = frameHfDbfs[k]
                    zcrSum += frameZcrPerMs[k]
                }
                val meanZcr = zcrSum / rLen.coerceAtLeast(1)
                if (maxHf < hfThresholdDb && meanZcr < 1.2f) {
                    for (k in r) mask[k] = false
                }
            }
        }
    }

    private fun amplitudeToDbfs(amp: Float): Float {
        val norm = (amp / 32768f).coerceAtLeast(1e-5f)
        return (20.0 * log10(norm.toDouble())).toFloat().coerceIn(-90f, 0f)
    }

    fun dbfsToAmplitude(dbfs: Float): Int {
        return (10.0.pow(dbfs.toDouble() / 20.0) * 32768.0).toInt().coerceIn(0, 32767)
    }

    private fun emptyReport(status: String) = SpeechQualityReport(
        primaryStatus = status,
        allIssues = listOf(status),
        peakAmplitude = 0,
        peakDbfs = -90f,
        avgSpeechRms = 0f,
        speechP85Dbfs = -90f,
        noiseFloorDbfs = -90f,
        snrDb = 0f,
        totalDurationMs = 0,
        activeSpeechDurationMs = 0,
        onsetMarginMs = 0,
        offsetMarginMs = 0,
        clippedSampleCount = 0,
        flatTopRunCount = 0,
        qualitySubReason = QualitySubReason.NONE,
        snrReliable = true,
        noiseSpreadDb = 0f,
        transientEventCount = 0
    )

    private fun evaluateLongWavStreaming(
        wavFile: File,
        header: WavPcmDecoder.WavHeaderInfo,
        sampleRate: Int,
        lowVolumeRmsThreshold: Float
    ): SpeechQualityReport? {
        val totalFramesExpected = header.totalFrames
        if (totalFramesExpected < 2L) return null

        val winLen = ((sampleRate * 10) / 1000).coerceAtLeast(80)
        val hopLen = ((sampleRate * 5) / 1000).coerceAtLeast(40)
        val expectedNumFramesLong = if (totalFramesExpected >= winLen.toLong()) {
            1L + (totalFramesExpected - winLen.toLong()) / hopLen.toLong()
        } else {
            1L
        }
        if (expectedNumFramesLong <= 0L || expectedNumFramesLong > Int.MAX_VALUE.toLong()) return null
        val maxFrameSlots = expectedNumFramesLong.toInt()

        val frameRms = FloatArray(maxFrameSlots)
        val frameDbfs = FloatArray(maxFrameSlots)
        val frameHfDbfs = FloatArray(maxFrameSlots)
        val frameZcrPerMs = FloatArray(maxFrameSlots)
        val frameDurationMs = (winLen * 1000f) / sampleRate

        // 2nd-order 95 Hz Butterworth HPF state (identical coefficients to applyButterworthHighPass95Hz)
        val w0 = 2.0 * PI * 95.0 / sampleRate
        val cosW0 = cos(w0)
        val alpha = sin(w0) / sqrt(2.0)
        val a0 = 1.0 + alpha
        val b0 = ((1.0 + cosW0) * 0.5) / a0
        val b1 = (-(1.0 + cosW0)) / a0
        val b2 = b0
        val a1 = (-2.0 * cosW0) / a0
        val a2 = (1.0 - alpha) / a0
        var x1 = 0.0
        var x2 = 0.0
        var y1 = 0.0
        var y2 = 0.0

        // Sample-level peak/saturation/flat-top state
        var maxAbsSample = 0
        var clippedSamples = 0
        var consecSaturatedPairs = 0
        var flatTopRuns = 0
        var currentFlatRun = 1
        var hasPrevSample = false
        var prevSample = 0
        var totalSamplesRead = 0L

        var peakFrameDbfs = -90f
        var peakHfDbfs = -90f

        var hpBuf = FloatArray(winLen + 32_768)
        var bufStartGlobalIdx = 0L
        var bufLen = 0
        var prevBeforeBuf = 0f
        var nextFrame = 0

        WavPcmDecoder.streamMonoFloat(wavFile) { chunk, count ->
            if (bufLen + count > hpBuf.size) {
                hpBuf = hpBuf.copyOf(max(hpBuf.size * 2, bufLen + count))
            }
            for (i in 0 until count) {
                val v = (chunk[i] * 32768f).roundToInt().coerceIn(-32768, 32767)
                val absV = abs(v)
                if (absV > maxAbsSample) maxAbsSample = absV
                if (absV >= 32500) clippedSamples++
                if (hasPrevSample) {
                    val sameSign = (v > 0 && prevSample > 0) || (v < 0 && prevSample < 0)
                    if (absV >= 32600 && abs(prevSample) >= 32600 && sameSign) {
                        consecSaturatedPairs++
                    }
                    if (absV >= 29500 && abs(v - prevSample) <= 2 && sameSign) {
                        currentFlatRun++
                        if (currentFlatRun == 3) flatTopRuns++
                    } else {
                        currentFlatRun = 1
                    }
                }
                prevSample = v
                hasPrevSample = true

                val x0 = v.toDouble()
                val y0 = b0 * x0 + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                hpBuf[bufLen++] = y0.toFloat()
                x2 = x1
                x1 = x0
                y2 = y1
                y1 = y0
            }
            totalSamplesRead += count.toLong()

            while (nextFrame < maxFrameSlots) {
                val frameGlobalStart = nextFrame.toLong() * hopLen.toLong()
                val relStart = (frameGlobalStart - bufStartGlobalIdx).toInt()
                if (relStart + winLen > bufLen) break

                var sqSum = 0.0
                var hfSqSum = 0.0
                var zeroCrossings = 0
                var prevCentered = hpBuf[relStart]
                val prevRawAtStart = if (frameGlobalStart == 0L) {
                    prevCentered
                } else if (relStart > 0) {
                    hpBuf[relStart - 1]
                } else {
                    prevBeforeBuf
                }

                for (k in 0 until winLen) {
                    val centered = hpBuf[relStart + k]
                    sqSum += centered.toDouble() * centered.toDouble()
                    val preEmph = if (k == 0) {
                        centered - 0.97f * prevRawAtStart
                    } else {
                        centered - 0.97f * prevCentered
                    }
                    hfSqSum += preEmph.toDouble() * preEmph.toDouble()
                    if (k > 0 && ((centered >= 0f && prevCentered < 0f) || (centered < 0f && prevCentered >= 0f))) {
                        zeroCrossings++
                    }
                    prevCentered = centered
                }

                val rms = sqrt(sqSum / winLen).toFloat()
                val hfRms = sqrt(hfSqSum / winLen).toFloat()
                val db = amplitudeToDbfs(rms)
                val hfDb = amplitudeToDbfs(hfRms)

                frameRms[nextFrame] = rms
                frameDbfs[nextFrame] = db
                frameHfDbfs[nextFrame] = hfDb
                frameZcrPerMs[nextFrame] = zeroCrossings / frameDurationMs.coerceAtLeast(1f)

                if (db > peakFrameDbfs) peakFrameDbfs = db
                if (hfDb > peakHfDbfs) peakHfDbfs = hfDb
                nextFrame++
            }

            val nextNeededGlobal = nextFrame.toLong() * hopLen.toLong()
            val drop = (nextNeededGlobal - bufStartGlobalIdx).toInt().coerceIn(0, bufLen)
            if (drop > 0) {
                prevBeforeBuf = hpBuf[drop - 1]
                val keep = bufLen - drop
                if (keep > 0) {
                    System.arraycopy(hpBuf, drop, hpBuf, 0, keep)
                }
                bufStartGlobalIdx += drop.toLong()
                bufLen = keep
            }
        } ?: return null

        if (totalSamplesRead < 2L || nextFrame <= 0) return null

        val totalDurationMs = ((totalSamplesRead * 1000L) / sampleRate.toLong())
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val isClipped = clippedSamples >= 8 || flatTopRuns >= 2 || consecSaturatedPairs >= 2
        val peakDbfs = amplitudeToDbfs(maxAbsSample.toFloat())
        if (totalDurationMs < 220) {
            val status = if (isClipped) "削波/过载" else "极短/空音"
            return SpeechQualityReport(
                primaryStatus = status,
                allIssues = listOf(status),
                peakAmplitude = maxAbsSample,
                peakDbfs = peakDbfs,
                avgSpeechRms = 0f,
                speechP85Dbfs = -60f,
                noiseFloorDbfs = -60f,
                snrDb = 0f,
                totalDurationMs = totalDurationMs,
                activeSpeechDurationMs = 0,
                onsetMarginMs = 0,
                offsetMarginMs = 0,
                clippedSampleCount = clippedSamples,
                flatTopRunCount = flatTopRuns
            )
        }

        val numFrames = nextFrame
        val fRms = if (numFrames == maxFrameSlots) frameRms else frameRms.copyOf(numFrames)
        val fDbfs = if (numFrames == maxFrameSlots) frameDbfs else frameDbfs.copyOf(numFrames)
        val fHfDbfs = if (numFrames == maxFrameSlots) frameHfDbfs else frameHfDbfs.copyOf(numFrames)
        val fZcr = if (numFrames == maxFrameSlots) frameZcrPerMs else frameZcrPerMs.copyOf(numFrames)

        val sortedDb = fDbfs.copyOf().apply { sort() }
        val sortedHfDb = fHfDbfs.copyOf().apply { sort() }
        val sortedZcr = fZcr.copyOf().apply { sort() }
        val p10Index = ((numFrames - 1) * 0.10f).toInt().coerceIn(0, numFrames - 1)
        val p20Index = ((numFrames - 1) * 0.20f).toInt().coerceIn(0, numFrames - 1)
        val p95Index = ((numFrames - 1) * 0.95f).toInt().coerceIn(0, numFrames - 1)
        val initNoiseFloorDbfs = sortedDb[p10Index].coerceIn(-78f, -12f)
        val initHfNoiseFloorDbfs = sortedHfDb[p10Index].coerceIn(-80f, -14f)
        val dynamicRangeDb = sortedDb[p95Index] - sortedDb[p20Index]
        val medianZcrPerMs = sortedZcr[numFrames / 2]

        val headCheckCount = min(3, numFrames)
        var initHeadMeanDb = 0f
        for (i in 0 until headCheckCount) initHeadMeanDb += fDbfs[i]
        initHeadMeanDb /= headCheckCount.coerceAtLeast(1)

        val tailCheckCount = min(4, numFrames)
        var initTailMeanDb = 0f
        for (i in (numFrames - tailCheckCount) until numFrames) initTailMeanDb += fDbfs[i]
        initTailMeanDb /= tailCheckCount.coerceAtLeast(1)

        val wallToWallSpeech = initNoiseFloorDbfs > -36.0f &&
            peakFrameDbfs > -25.0f &&
            initHeadMeanDb > -34.0f &&
            initTailMeanDb > -34.0f &&
            medianZcrPerMs < 4.5f &&
            (dynamicRangeDb >= 4.0f || peakFrameDbfs > -18.0f)

        val cleanMask = buildClassicSpeechMask(
            numFrames = numFrames,
            sampleRate = sampleRate,
            hopLen = hopLen,
            frameDbfs = fDbfs,
            frameHfDbfs = fHfDbfs,
            frameZcrPerMs = fZcr,
            initNoiseFloorDbfs = initNoiseFloorDbfs,
            initHfNoiseFloorDbfs = initHfNoiseFloorDbfs,
            peakFrameDbfs = peakFrameDbfs,
            peakHfDbfs = peakHfDbfs,
            wallToWallSpeech = wallToWallSpeech
        )

        val hopMs = (hopLen * 1000f) / sampleRate
        val winMs = (winLen * 1000f) / sampleRate

        return finalizeClassicEvaluation(
            totalDurationMs = totalDurationMs,
            maxAbsSample = maxAbsSample,
            peakDbfs = peakDbfs,
            clippedSamples = clippedSamples,
            flatTopRuns = flatTopRuns,
            isClipped = isClipped,
            lowVolumeRmsThreshold = lowVolumeRmsThreshold,
            numFrames = numFrames,
            hopMs = hopMs,
            winMs = winMs,
            frameRms = fRms,
            frameDbfs = fDbfs,
            frameHfDbfs = fHfDbfs,
            frameZcrPerMs = fZcr,
            peakFrameDbfs = peakFrameDbfs,
            peakHfDbfs = peakHfDbfs,
            initNoiseFloorDbfs = initNoiseFloorDbfs,
            initHfNoiseFloorDbfs = initHfNoiseFloorDbfs,
            dynamicRangeDb = dynamicRangeDb,
            wallToWallSpeech = wallToWallSpeech,
            effectiveMask = cleanMask
        )
    }
}
