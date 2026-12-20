package com.example.audio

import com.example.i18n.S
import com.example.i18n.withArgs
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.*

object FormantTrajectoryAndSpectrogramExtractor {

    private data class FormantPeakCand(
        val freqHz: Int,
        val bandwidthHz: Double,
        val powerDb: Double,
        val prominenceDb: Double
    )

    private data class AnchorTupleCand(
        val f1: Int,
        val f2: Int,
        val f3: Int,
        val emitScore: Double
    )

    private data class BlackmanSincCacheKey(
        val decimation: Int,
        val numTaps: Int
    )

    private data class PolyphaseTableCacheKey(
        val sampleRate: Int,
        val targetFsBits: Long
    )

    private class PolyphaseFilterTable(
        val firHalf: Int,
        val numPhases: Int,
        val phaseTable: Array<DoubleArray>
    )

    private const val MAX_RESAMPLER_FILTER_CACHE_ENTRIES = 64

    private val spectrogramCache = ConcurrentHashMap<String, WidebandSpectrogramData>()
    private val blackmanSincLowpassCache = ConcurrentHashMap<BlackmanSincCacheKey, DoubleArray>()
    private val polyphaseFilterTableCache = ConcurrentHashMap<PolyphaseTableCacheKey, PolyphaseFilterTable>()

    fun clearCache() {
        spectrogramCache.clear()
        blackmanSincLowpassCache.clear()
        polyphaseFilterTableCache.clear()
    }

    internal fun resamplerFirCacheSize(): Int = blackmanSincLowpassCache.size

    internal fun resamplerPolyphaseCacheSize(): Int = polyphaseFilterTableCache.size

    internal fun resamplerFirIdentityHash(decimation: Int, numTaps: Int): Int? {
        if (decimation <= 0 || numTaps <= 0) return null
        val cached = blackmanSincLowpassCache[BlackmanSincCacheKey(decimation, numTaps)] ?: return null
        return System.identityHashCode(cached)
    }

    internal fun resamplerPolyphaseIdentityHash(sampleRate: Int, targetFs: Double): Int? {
        if (sampleRate <= 0 || !targetFs.isFinite() || targetFs <= 0.0) return null
        val cached = polyphaseFilterTableCache[PolyphaseTableCacheKey(sampleRate, targetFs.toBits())] ?: return null
        return System.identityHashCode(cached)
    }

    internal fun warmBlackmanSincFilterCacheForTest(decimation: Int, numTaps: Int): Int {
        return System.identityHashCode(getOrDesignBlackmanSincLowpass(decimation, numTaps))
    }

    /**
     * Evaluates neural syllable confidence C_nn in [0, 1] over [startSec, endSec].
     * Returns 0f when [profile] is null, does not overlap the interval, or lacks >= 3 sonorant vowel frames.
     */
    internal fun computeNeuralSyllableConfidence(
        profile: SegAcousticProfile?,
        startSec: Double,
        endSec: Double
    ): Float {
        if (profile == null || profile.numFrames <= 0 || !startSec.isFinite() || !endSec.isFinite() || endSec <= startSec) {
            return 0f
        }
        val hopSec = profile.hopMs.coerceAtLeast(1) / 1000.0
        val rawF0 = floor((startSec - profile.originSec) / hopSec).toInt()
        val rawF1 = ceil((endSec - profile.originSec) / hopSec).toInt()
        if (rawF1 < 0 || rawF0 >= profile.numFrames) return 0f

        val f0 = rawF0.coerceIn(0, profile.numFrames - 1)
        val f1 = rawF1.coerceIn(f0, profile.numFrames - 1)
        var vMax = 0f
        var validVowelFrames = 0
        for (f in f0..f1) {
            val pVowel = profile.frameProb(f, SegAcousticProfile.CH_VOWEL)
            val sonority = profile.frameProb(f, SegAcousticProfile.CH_SONORITY)
            if (pVowel > vMax) vMax = pVowel
            if (pVowel >= 0.35f && sonority >= 0.40f) {
                validVowelFrames++
            }
        }
        if (validVowelFrames < 3) return 0f
        return ((vMax - 0.35f) / 0.35f).coerceIn(0f, 1f)
    }

    private fun smooth3Tap(src: FloatArray): FloatArray {
        val n = src.size
        if (n < 2) return src.copyOf()
        val out = FloatArray(n)
        out[0] = 0.75f * src[0] + 0.25f * src[1]
        for (i in 1 until n - 1) {
            out[i] = 0.25f * src[i - 1] + 0.50f * src[i] + 0.25f * src[i + 1]
        }
        out[n - 1] = 0.25f * src[n - 2] + 0.75f * src[n - 1]
        return out
    }

    private fun safeRoundToInt(value: Double, fallback: Int = 0): Int =
        if (value.isFinite()) value.coerceIn(-1e9, 1e9).roundToInt() else fallback

    private fun safeRoundToInt(value: Float, fallback: Int = 0): Int =
        if (value.isFinite()) value.coerceIn(-1e9f, 1e9f).roundToInt() else fallback

    private fun quantileInRange(arr: FloatArray, from: Int, toInclusive: Int, q: Double): Float {
        if (from > toInclusive || arr.isEmpty()) return 0f
        val lo = from.coerceIn(0, arr.lastIndex)
        val hi = toInclusive.coerceIn(lo, arr.lastIndex)
        val len = hi - lo + 1
        val copy = FloatArray(len) { arr[lo + it] }
        copy.sort()
        val safeQ = if (q.isFinite()) q.coerceIn(0.0, 1.0) else 0.5
        val idx = safeRoundToInt((len - 1) * safeQ, 0).coerceIn(0, len - 1)
        return copy[idx]
    }

    /**
     * Type-safe entry point enforcing the zero-destruction archive invariant:
     * formant trajectories (F1-F3) strictly consume [RawFieldPcm] and can never
     * accidentally accept [AuxDenoisedPcm].
     */
    fun extractSyllableFormantTrajectory(
        pcm: RawFieldPcm,
        segStart: Int,
        segEnd: Int,
        sampleRate: Int,
        syllableIndex: Int,
        syllableLabel: String,
        syllableMeanF0: Float,
        isHighRegister: Boolean,
        isMidRegister: Boolean,
        acousticProfile: SegAcousticProfile? = null
    ): SyllableFormantTrajectory {
        return extractSyllableFormantTrajectoryImpl(
            pcm = pcm.samples,
            segStart = segStart,
            segEnd = segEnd,
            sampleRate = sampleRate,
            syllableIndex = syllableIndex,
            syllableLabel = syllableLabel,
            syllableMeanF0 = syllableMeanF0,
            isHighRegister = isHighRegister,
            isMidRegister = isMidRegister,
            acousticProfile = acousticProfile
        )
    }

    /**
     * Extracts a 9-anchor Praat-grade LPC + Viterbi Formant Trajectory for a single syllable
     * within [segStart..segEnd], automatically classifying steady Monophthongs vs Diphthongs vs Triphthongs
     * in perceptual Bark space while rejecting consonant locus transitions and (when [acousticProfile] is
     * available with sufficient confidence) dynamically de-nasalizing nasal codas (`-n/-ŋ`).
     */
    fun extractSyllableFormantTrajectory(
        pcm: FloatArray,
        segStart: Int,
        segEnd: Int,
        sampleRate: Int,
        syllableIndex: Int,
        syllableLabel: String,
        syllableMeanF0: Float,
        isHighRegister: Boolean,
        isMidRegister: Boolean,
        acousticProfile: SegAcousticProfile? = null
    ): SyllableFormantTrajectory {
        return extractSyllableFormantTrajectory(
            pcm = RawFieldPcm(pcm),
            segStart = segStart,
            segEnd = segEnd,
            sampleRate = sampleRate,
            syllableIndex = syllableIndex,
            syllableLabel = syllableLabel,
            syllableMeanF0 = syllableMeanF0,
            isHighRegister = isHighRegister,
            isMidRegister = isMidRegister,
            acousticProfile = acousticProfile
        )
    }

    private fun extractSyllableFormantTrajectoryImpl(
        pcm: FloatArray,
        segStart: Int,
        segEnd: Int,
        sampleRate: Int,
        syllableIndex: Int,
        syllableLabel: String,
        syllableMeanF0: Float,
        isHighRegister: Boolean,
        isMidRegister: Boolean,
        acousticProfile: SegAcousticProfile? = null
    ): SyllableFormantTrajectory {
        val emptyFallback = SyllableFormantTrajectory(
            syllableIndex = syllableIndex,
            syllableLabel = syllableLabel,
            vowelType = VowelGlideType.MONOPHTHONG,
            anchors = emptyList(),
            onsetF1 = 0,
            onsetF2 = 0,
            nucleusF1 = 0,
            nucleusF2 = 0,
            nucleusF3 = 0,
            targetF1 = 0,
            targetF2 = 0,
            barkGlideSpan = 0f,
            trajectoryAngleDeg = 0f,
            trajectorySummary = S.acoustics.noStableFormantDetected
        )

        val segLen = segEnd - segStart
        val minSegSamples = (sampleRate * 0.023).roundToInt().coerceAtLeast(256)
        if (segLen < minSegSamples || sampleRate < 8000) return emptyFallback

        // 1. Anti-aliased Blackman-windowed sinc resampling/decimation to ~11,025 Hz (female) / ~10,000 Hz (male)
        val targetFs = if (isHighRegister) 11025.0 else 10000.0
        val resampled = resampleForLpc(pcm, segStart, segEnd, sampleRate, targetFs)
        val decimated = resampled.samples
        val decLen = decimated.size
        val fsLpc = resampled.fsLpc.roundToInt().coerceAtLeast(4000)
        val stepSamples = resampled.stepSamples
        // Praat canonical physical Gaussian window is 2 * 25ms = 50ms for high F1/F2 resolution!
        val scanWinLen = (fsLpc * 0.025).roundToInt().coerceIn(128, 512)
        val winLen = (fsLpc * 0.050).roundToInt().coerceIn(256, 1024).coerceAtMost((decLen - 4).coerceAtLeast(128))
        if (decLen < scanWinLen + 8 || decLen < winLen + 4) return emptyFallback

        // 2. Scan 5ms hops with dual-band oral/nasal energy ratios + fricative rejection
        //    to isolate the true oral vowel core (trimming m-/n- nasal onsets and -n/-ng nasal codas
        //    while preserving close [i]/[u] offglides).
        val scanHop = (fsLpc * 0.005).roundToInt().coerceAtLeast(16)
        var scanNfft = 1
        while (scanNfft < scanWinLen) scanNfft = scanNfft shl 1
        val scanHann = DoubleArray(scanWinLen) { i ->
            0.5 - 0.5 * cos(2.0 * Math.PI * i / (scanWinLen - 1).coerceAtLeast(1))
        }
        val fftRe = DoubleArray(scanNfft)
        val fftIm = DoubleArray(scanNfft)
        val binHz = fsLpc.toDouble() / scanNfft

        data class ScanFrame(
            val centerIdx: Int,
            val startIdx: Int,
            val rms: Double,
            val zcrHz: Double,
            val midRatio: Double,
            val hiOralRatio: Double,
            val fricRatio: Double,
            val localF0Hz: Float
        )
        val scanFrames = ArrayList<ScanFrame>()
        var maxVoicedScanRms = 1e-6

        var p = 0
        while (p <= decLen - scanWinLen) {
            var meanSum = 0.0
            for (i in 0 until scanWinLen) meanSum += decimated[p + i]
            val fMean = meanSum / scanWinLen

            var sumSq = 0.0
            var zc = 0
            var prevSign = (decimated[p] - fMean) >= 0.0
            for (i in 0 until scanWinLen) {
                val d = decimated[p + i] - fMean
                sumSq += d * d
                val currSign = d >= 0.0
                if (i > 0 && currSign != prevSign) zc++
                prevSign = currSign
                fftRe[i] = d * scanHann[i]
                fftIm[i] = 0.0
            }
            for (i in scanWinLen until scanNfft) {
                fftRe[i] = 0.0
                fftIm[i] = 0.0
            }
            fftRadix2(fftRe, fftIm, scanNfft)

            var eLow = 1e-12
            var eMid = 1e-12
            var eHiOral = 1e-12
            var eFric = 1e-12
            val halfBins = scanNfft / 2
            for (b in 1..halfBins) {
                val hz = b * binHz
                val pwr = fftRe[b] * fftRe[b] + fftIm[b] * fftIm[b]
                when {
                    hz in 80.0..480.0 -> eLow += pwr
                    hz in 480.0..1900.0 -> eMid += pwr
                    hz in 1900.0..3500.0 -> eHiOral += pwr
                    hz > 3500.0 -> eFric += pwr
                }
            }

            val rms = sqrt(sumSq / scanWinLen)
            val zcrHz = zc.toDouble() * fsLpc / (2.0 * scanWinLen)
            // RMS amplitude ratios (sqrt of band power ratios) so the 0.12 / 0.035 pure-nasal-murmur
            // thresholds operate on amplitude scale (-18 dB / -29 dB) and preserve close [i]/[u]/[ei]/[ou] offglides.
            val midRatio = sqrt(eMid / eLow)
            val hiOralRatio = sqrt(eHiOral / eLow)
            val fricRatio = eFric / (eLow + eMid + eHiOral + eFric)

            if (fricRatio < 0.35 && zcrHz < 3200.0 && rms > maxVoicedScanRms) {
                maxVoicedScanRms = rms
            }
            scanFrames.add(
                ScanFrame(
                    centerIdx = p + scanWinLen / 2,
                    startIdx = p,
                    rms = rms,
                    zcrHz = zcrHz,
                    midRatio = midRatio,
                    hiOralRatio = hiOralRatio,
                    fricRatio = fricRatio,
                    localF0Hz = syllableMeanF0
                )
            )
            p += scanHop
        }
        if (scanFrames.isEmpty()) return emptyFallback

        val refRms = maxVoicedScanRms.coerceAtLeast(1e-6)
        val segStartSec = segStart.toDouble() / sampleRate.toDouble()
        val segEndSec = segEnd.toDouble() / sampleRate.toDouble()
        val neuralConf = computeNeuralSyllableConfidence(acousticProfile, segStartSec, segEndSec)
        val activeProfile = if (neuralConf >= 0.25f) acousticProfile else null

        var bestRunStart = -1
        var bestRunEnd = -1
        var neuralApplied = false
        var hasNasalCoda = false

        if (activeProfile != null) {
            val nScan = scanFrames.size
            val rawPVowel = FloatArray(nScan)
            val rawPNasal = FloatArray(nScan)
            val rawPObs = FloatArray(nScan)
            val rawPStop = FloatArray(nScan)
            val rawPGlide = FloatArray(nScan)
            val rawVoicing = FloatArray(nScan)
            val rawNasality = FloatArray(nScan)
            val rawSonority = FloatArray(nScan)
            for (i in 0 until nScan) {
                val tSec = (segStart + scanFrames[i].centerIdx * stepSamples) / sampleRate.toDouble()
                rawPVowel[i] = activeProfile.sample(tSec, SegAcousticProfile.CH_VOWEL)
                rawPNasal[i] = activeProfile.sample(tSec, SegAcousticProfile.CH_NASAL)
                rawPObs[i] = activeProfile.sample(tSec, SegAcousticProfile.CH_OBSTRUENT)
                rawPStop[i] = activeProfile.sample(tSec, SegAcousticProfile.CH_STOP_CL)
                rawPGlide[i] = activeProfile.sample(tSec, SegAcousticProfile.CH_LIQUID_GLIDE)
                rawVoicing[i] = activeProfile.sample(tSec, SegAcousticProfile.CH_VOICING)
                rawNasality[i] = activeProfile.sample(tSec, SegAcousticProfile.CH_NASALITY)
                rawSonority[i] = activeProfile.sample(tSec, SegAcousticProfile.CH_SONORITY)
            }
            val pVowel = smooth3Tap(rawPVowel)
            val pNasal = smooth3Tap(rawPNasal)
            val pObs = smooth3Tap(rawPObs)
            val pStop = smooth3Tap(rawPStop)
            val pGlide = smooth3Tap(rawPGlide)
            val voicing = smooth3Tap(rawVoicing)
            val nasality = smooth3Tap(rawNasality)
            val sonority = smooth3Tap(rawSonority)
            val nScore = FloatArray(nScan) { i -> 0.60f * pNasal[i] + 0.40f * nasality[i] }

            // 1. Neural + energy dual-locked main vowel core (0.55*p_glide protects diphthongs/triphthongs)
            val isNeuralCore = BooleanArray(nScan) { i ->
                scanFrames[i].rms >= refRms * 0.16 &&
                    (pVowel[i] + 0.55f * pGlide[i] >= 0.35f) &&
                    (pObs[i] + pStop[i] < 0.45f) &&
                    voicing[i] >= 0.45f &&
                    sonority[i] >= 0.42f
            }
            var nRunStart = -1
            var nRunEnd = -1
            var nBestWeight = -1.0
            var cur = 0
            while (cur < nScan) {
                if (!isNeuralCore[cur]) {
                    cur++
                    continue
                }
                val rStart = cur
                var rEnd = cur
                var rWeight = 0.0
                while (cur < nScan) {
                    if (isNeuralCore[cur]) {
                        rEnd = cur
                        rWeight += scanFrames[cur].rms * (0.4 + 0.6 * pVowel[cur])
                        cur++
                    } else if (cur + 1 < nScan && isNeuralCore[cur + 1] &&
                        scanFrames[cur].rms >= refRms * 0.12 &&
                        (pObs[cur] + pStop[cur] < 0.55f)
                    ) {
                        rEnd = cur + 1
                        rWeight += scanFrames[cur].rms * (0.4 + 0.6 * pVowel[cur])
                        cur++
                    } else {
                        break
                    }
                }
                if (rWeight > nBestWeight) {
                    nBestWeight = rWeight
                    nRunStart = rStart
                    nRunEnd = rEnd
                }
            }

            if (nRunStart >= 0 && nRunEnd - nRunStart + 1 >= 3) {
                neuralApplied = true
                val origL = nRunStart
                val origR = nRunEnd
                val hopMs = (scanHop * 1000.0 / fsLpc).coerceAtLeast(1.0)
                val origSpanFrames = (origR - origL + 1).coerceAtLeast(1)
                val minCoreMs = maxOf(45.0, minOf(65.0, 0.38 * (origSpanFrames * hopMs)))
                val minCoreFrames = ceil(minCoreMs / hopMs).toInt().coerceIn(1, origSpanFrames)

                val suffixMaxVowel = FloatArray(origSpanFrames)
                var runMaxV = 0f
                for (k in origR downTo origL) {
                    if (pVowel[k] > runMaxV) runMaxV = pVowel[k]
                    suffixMaxVowel[k - origL] = runMaxV
                }

                // 2. Left boundary: trim m-/n-/l- & obstruent/aspiration onsets (capped at 40% core)
                var trimL = origL
                val maxLeftL = minOf(origL + ((origR - origL) * 0.40).toInt(), origR - minCoreFrames + 1)
                while (trimL < maxLeftL) {
                    val isInitNasal = pNasal[trimL] >= 0.35f ||
                        (nScore[trimL] >= 0.42f && pNasal[trimL] >= 0.55f * pVowel[trimL])
                    val isInitObs = (pObs[trimL] + pStop[trimL] >= 0.30f) ||
                        (pVowel[trimL] < 0.35f && sonority[trimL] < 0.55f)
                    val hasStrongVowelRight = (trimL + 1 <= origR) && suffixMaxVowel[trimL + 1 - origL] >= 0.55f
                    val isInitLateral = pGlide[trimL] > 0.55f && pVowel[trimL] < 0.30f && hasStrongVowelRight
                    if (isInitNasal || isInitObs || isInitLateral) {
                        trimL++
                    } else {
                        break
                    }
                }

                // 3. Gradient nasal-coda activation (distinguishes true -n/-ng codas from ma/na progressive nasalization)
                var trimR = origR
                val midIdx = (trimL + ((trimR - trimL) * 0.45).roundToInt()).coerceIn(trimL, trimR)
                val extFrames = (40.0 / hopMs).roundToInt().coerceAtLeast(1)
                val extEndIdx = (trimR + extFrames).coerceAtMost(nScan - 1)
                var pNasTail = 0f
                var nTail = 0f
                for (k in midIdx..extEndIdx) {
                    if (pNasal[k] > pNasTail) pNasTail = pNasal[k]
                    if (nScore[k] > nTail) nTail = nScore[k]
                }
                val tTrimR = (segStart + scanFrames[trimR].centerIdx * stepSamples) / sampleRate.toDouble()
                val coveredPastRMs = (extEndIdx - trimR) * hopMs
                if (coveredPastRMs < 40.0) {
                    var dtMs = maxOf(5.0, coveredPastRMs + 5.0)
                    while (dtMs <= 40.0 + 1e-6) {
                        val tProbe = tTrimR + dtMs / 1000.0
                        val pn = activeProfile.sample(tProbe, SegAcousticProfile.CH_NASAL)
                        val nas = activeProfile.sample(tProbe, SegAcousticProfile.CH_NASALITY)
                        val ns = 0.60f * pn + 0.40f * nas
                        if (pn > pNasTail) pNasTail = pn
                        if (ns > nTail) nTail = ns
                        dtMs += 5.0
                    }
                }
                val aEarly = quantileInRange(nasality, trimL, midIdx, 0.50)
                hasNasalCoda = (pNasTail >= 0.32f || nTail >= 0.44f) &&
                    (nTail - 0.40f * aEarly >= 0.18f || pNasTail >= 0.48f)

                // 4. Two-stage right-boundary de-nasalization (only when hasNasalCoda == true)
                val minAllowedR = (trimL + minCoreFrames - 1).coerceAtMost(trimR)
                if (hasNasalCoda) {
                    // Stage 1: Hard trim pure nasal coda (-n / -ng)
                    var rOral = trimR
                    while (rOral > minAllowedR &&
                        (pNasal[rOral] >= 0.30f || pNasal[rOral] >= 0.55f * pVowel[rOral] || nScore[rOral] >= 0.46f)
                    ) {
                        rOral--
                    }
                    // Stage 2: Soft trim anticipatory nasalized vowel transition + 10ms Gaussian-wing pullback
                    val aBase = quantileInRange(nasality, trimL, rOral, 0.25)
                    val softNasThresh = maxOf(0.42f, aBase + 0.18f)
                    var rSoft = rOral
                    while (rSoft > minAllowedR) {
                        val pVowelDeclining = (rSoft > trimL && pVowel[rSoft] < pVowel[rSoft - 1] - 0.01f) ||
                            (rSoft > trimL + 1 && pVowel[rSoft] < pVowel[rSoft - 2] - 0.02f)
                        if (nasality[rSoft] >= softNasThresh && (pNasal[rSoft] >= 0.15f || pVowelDeclining)) {
                            rSoft--
                        } else {
                            break
                        }
                    }
                    val pullbackFrames = (10.0 / hopMs).roundToInt().coerceAtLeast(1)
                    trimR = (rSoft - pullbackFrames).coerceAtLeast(minAllowedR)
                } else {
                    // Protect diphthongs/triphthongs: strip only trailing obstruents or non-vowels
                    while (trimR > minAllowedR &&
                        (pObs[trimR] + pStop[trimR] >= 0.40f || pVowel[trimR] + pGlide[trimR] < 0.25f)
                    ) {
                        trimR--
                    }
                }
                bestRunStart = trimL
                bestRunEnd = trimR
            }
        }

        if (!neuralApplied) {
            var isFrameVoicedVowel = BooleanArray(scanFrames.size) { idx ->
                val sf = scanFrames[idx]
                sf.rms >= refRms * 0.22 && sf.fricRatio < 0.38 && sf.zcrHz < 3200.0
            }
            if (isFrameVoicedVowel.count { it } < 5) {
                isFrameVoicedVowel = BooleanArray(scanFrames.size) { idx ->
                    val sf = scanFrames[idx]
                    sf.rms >= refRms * 0.16 && sf.fricRatio < 0.45
                }
            }

            // Find the dominant contiguous voiced vowel core (bridging 1-frame micro-dips)
            var bestRunEnergy = -1.0
            var idxScan = 0
            while (idxScan < scanFrames.size) {
                if (!isFrameVoicedVowel[idxScan]) {
                    idxScan++
                    continue
                }
                val rStart = idxScan
                var rEnd = idxScan
                var rEnergy = 0.0
                while (idxScan < scanFrames.size) {
                    if (isFrameVoicedVowel[idxScan]) {
                        rEnd = idxScan
                        rEnergy += scanFrames[idxScan].rms
                        idxScan++
                    } else if (idxScan + 1 < scanFrames.size && isFrameVoicedVowel[idxScan + 1] &&
                        scanFrames[idxScan].rms >= refRms * 0.14
                    ) {
                        rEnd = idxScan + 1
                        rEnergy += scanFrames[idxScan].rms
                        idxScan++
                    } else {
                        break
                    }
                }
                if (rEnergy > bestRunEnergy) {
                    bestRunEnergy = rEnergy
                    bestRunStart = rStart
                    bestRunEnd = rEnd
                }
            }

            // Strictly trim ONLY pure nasal murmur at onset (m-/n-) and coda (-n/-ng):
            // collapsed mid-oral energy (midRatio < 0.12) AND collapsed high-oral energy (hiOralRatio < 0.035),
            // preserving close [i] (high hiOralRatio) and close [u] (high midRatio)!
            if (bestRunStart >= 0 && bestRunEnd > bestRunStart + 8) {
                val maxTrimStart = bestRunStart + ((bestRunEnd - bestRunStart) * 0.35).toInt()
                while (bestRunStart < maxTrimStart &&
                    scanFrames[bestRunStart].midRatio < 0.12 &&
                    scanFrames[bestRunStart].hiOralRatio < 0.035
                ) {
                    bestRunStart++
                }
                val minTrimEnd = bestRunStart + maxOf(6, ((bestRunEnd - bestRunStart) * 0.45).toInt())
                while (bestRunEnd > minTrimEnd &&
                    scanFrames[bestRunEnd].midRatio < 0.12 &&
                    scanFrames[bestRunEnd].hiOralRatio < 0.035
                ) {
                    bestRunEnd--
                }
            }
        }

        val voicedCenterStart: Int
        val voicedCenterEnd: Int
        if (bestRunStart >= 0 && bestRunEnd >= bestRunStart) {
            voicedCenterStart = scanFrames[bestRunStart].centerIdx
            voicedCenterEnd = scanFrames[bestRunEnd].centerIdx
        } else {
            voicedCenterStart = (decLen * 0.20).toInt()
            voicedCenterEnd = (decLen * 0.80).toInt().coerceAtLeast(voicedCenterStart)
        }

        val voicedSpanSamples = (voicedCenterEnd - voicedCenterStart + scanWinLen).coerceAtLeast(scanWinLen)
        val voicedDurMs = ((voicedSpanSamples * 1000L) / fsLpc.coerceAtLeast(1)).toInt()
        val usableVoicedTravel = (voicedCenterEnd - voicedCenterStart).coerceAtLeast(0)

        val onsetLocusTrim = minOf((fsLpc * 0.012).roundToInt(), (usableVoicedTravel * 0.06).roundToInt())
        val offsetRelaxTrim = minOf((fsLpc * 0.012).roundToInt(), (usableVoicedTravel * 0.06).roundToInt())
        val coreCenterStart = voicedCenterStart + onsetLocusTrim
        val coreCenterEnd = (voicedCenterEnd - offsetRelaxTrim).coerceAtLeast(coreCenterStart)

        // Sample 9 time-normalized anchors across the pure oral vowel core (centered on 50ms Gaussian LPC window)
        val anchorCount = 9
        val halfLpc = winLen / 2
        val anchorStarts = IntArray(anchorCount) { idx ->
            val cPos = if (coreCenterEnd <= coreCenterStart) {
                coreCenterStart
            } else {
                (coreCenterStart + (coreCenterEnd - coreCenterStart) * idx.toDouble() / (anchorCount - 1.0)).roundToInt()
            }
            (cPos - halfLpc).coerceIn(0, decLen - winLen)
        }

        val preEmphAlpha = exp(-2.0 * Math.PI * 50.0 / fsLpc)
        val baseLpcOrder = if (isHighRegister) 11 else 12
        val lpcOrder = (if (fsLpc > 12500) (fsLpc / 1000.0).roundToInt() + 2 else baseLpcOrder)
            .coerceIn(baseLpcOrder, 22)

        val anchorCandidatesList = ArrayList<List<AnchorTupleCand>>(anchorCount)
        val anchorConfidences = FloatArray(anchorCount)
        val anchorNScore = FloatArray(anchorCount)
        val anchorLocalF0 = FloatArray(anchorCount)

        for (aIdx in 0 until anchorCount) {
            val fStart = anchorStarts[aIdx]
            var rawSumSq = 0.0
            for (i in 0 until winLen) {
                val s = decimated[fStart + i]
                rawSumSq += s * s
            }
            val localRms = sqrt(rawSumSq / winLen)
            var conf = (localRms / refRms).toFloat().coerceIn(0.15f, 1.0f)
            if (neuralApplied && activeProfile != null) {
                val anchorCenterSec = (segStart + (fStart + winLen / 2) * stepSamples) / sampleRate.toDouble()
                val aNasal = activeProfile.sample(anchorCenterSec, SegAcousticProfile.CH_NASAL)
                val aNasality = activeProfile.sample(anchorCenterSec, SegAcousticProfile.CH_NASALITY)
                val aNs = (0.60f * aNasal + 0.40f * aNasality).coerceIn(0f, 1f)
                anchorNScore[aIdx] = aNs
                val oralPurity = (1f - 0.65f * aNs).coerceIn(0.15f, 1.0f)
                conf = (conf * oralPurity).coerceIn(0.10f, 1.0f)
            }
            anchorConfidences[aIdx] = conf

            val nearestScan = scanFrames.minByOrNull { abs(it.startIdx - fStart) }
            val localF0 = if (nearestScan != null && nearestScan.localF0Hz > 60f) {
                nearestScan.localF0Hz
            } else {
                syllableMeanF0
            }
            anchorLocalF0[aIdx] = localF0

            val cands = extractFrameFormantTuples(
                decimated = decimated,
                frameStart = fStart,
                winLen = winLen,
                fsLpc = fsLpc,
                preEmphAlpha = preEmphAlpha,
                order = lpcOrder,
                syllableMeanF0 = localF0,
                isHighRegister = isHighRegister,
                isMidRegister = isMidRegister
            )
            anchorCandidatesList.add(cands)
        }

        if (anchorCandidatesList.any { it.isEmpty() }) {
            return emptyFallback
        }

        // 3. Viterbi Dynamic Programming for smooth F1/F2/F3 track continuity across the 9 anchors
        val chosenTuples = solveViterbiFormantTrack(anchorCandidatesList)

        // 4. 3-tap Hann smoothing to suppress single-frame harmonic crossings while preserving glide slopes
        val rawF1 = chosenTuples.map { it.f1 }.toIntArray()
        val rawF2 = chosenTuples.map { it.f2 }.toIntArray()
        val rawF3 = chosenTuples.map { it.f3 }.toIntArray()

        val smoothF1 = IntArray(anchorCount)
        val smoothF2 = IntArray(anchorCount)
        val smoothF3 = IntArray(anchorCount)
        for (i in 0 until anchorCount) {
            when (i) {
                0 -> {
                    smoothF1[i] = (0.84 * rawF1[0] + 0.16 * rawF1[1]).roundToInt()
                    smoothF2[i] = (0.84 * rawF2[0] + 0.16 * rawF2[1]).roundToInt()
                    smoothF3[i] = (0.84 * rawF3[0] + 0.16 * rawF3[1]).roundToInt()
                }
                anchorCount - 1 -> {
                    val last = anchorCount - 1
                    smoothF1[i] = (0.16 * rawF1[last - 1] + 0.84 * rawF1[last]).roundToInt()
                    smoothF2[i] = (0.16 * rawF2[last - 1] + 0.84 * rawF2[last]).roundToInt()
                    smoothF3[i] = (0.16 * rawF3[last - 1] + 0.84 * rawF3[last]).roundToInt()
                }
                else -> {
                    smoothF1[i] = (0.25 * rawF1[i - 1] + 0.50 * rawF1[i] + 0.25 * rawF1[i + 1]).roundToInt()
                    smoothF2[i] = (0.25 * rawF2[i - 1] + 0.50 * rawF2[i] + 0.25 * rawF2[i + 1]).roundToInt()
                    smoothF3[i] = (0.25 * rawF3[i - 1] + 0.50 * rawF3[i] + 0.25 * rawF3[i + 1]).roundToInt()
                }
            }
        }

        val anchorFrames = (0 until anchorCount).map { i ->
            val centerOffsetInPcm = (anchorStarts[i] + winLen / 2) * stepSamples
            val relPos = (centerOffsetInPcm.toFloat() / segLen.toFloat()).coerceIn(0.05f, 0.95f)
            FormantAnchorFrame(
                normPos = relPos,
                timeSec = ((segStart + centerOffsetInPcm) / sampleRate.toDouble()).toFloat(),
                f1Hz = smoothF1[i],
                f2Hz = smoothF2[i],
                f3Hz = smoothF3[i],
                confidence = anchorConfidences[i]
            )
        }

        // 5. Pure Objective Trajectory Geometry in Perceptual Bark Space (B1, B2)
        val b1Arr = FloatArray(anchorCount) { PhoneticScaleUtils.hzToBark(smoothF1[it].toFloat()) }
        val b2Arr = FloatArray(anchorCount) { PhoneticScaleUtils.hzToBark(smoothF2[it].toFloat()) }

        val lastIdx = anchorCount - 1
        val stepDists = FloatArray(anchorCount - 1)
        for (i in 0 until anchorCount - 1) {
            stepDists[i] = hypot(b1Arr[i + 1] - b1Arr[i], b2Arr[i + 1] - b2Arr[i])
        }

        val effStartIdx = if (stepDists[0] <= 0.85f) 0 else 1
        val effEndIdx = (if (stepDists[lastIdx - 1] <= 0.85f) lastIdx else lastIdx - 1).coerceAtLeast(effStartIdx + 1)

        val b1Start = b1Arr[effStartIdx]
        val b2Start = b2Arr[effStartIdx]
        val b1End = b1Arr[effEndIdx]
        val b2End = b2Arr[effEndIdx]

        val rawDb1 = b1End - b1Start
        val rawDb2 = b2End - b2Start
        val rawNetSpanBark = hypot(rawDb1, rawDb2)
        val effectiveNetSpanBark = rawNetSpanBark

        // Interior core movement across [1 -> 7], [2 -> 6], and second half [3 -> 8]
        val coreSpan17Bark = hypot(b1Arr[7] - b1Arr[1], b2Arr[7] - b2Arr[1])
        val coreSpanBark = hypot(b1Arr[6] - b1Arr[2], b2Arr[6] - b2Arr[2])
        val lateSpan38Bark = hypot(b1Arr[lastIdx] - b1Arr[3], b2Arr[lastIdx] - b2Arr[3])
        val earlySpan04Bark = hypot(b1Arr[4] - b1Start, b2Arr[4] - b2Start)

        var pathLenBark = 0f
        var maxSingleStepBark = 0f
        var maxStepIdx = effStartIdx
        for (i in effStartIdx until effEndIdx) {
            val stepDist = stepDists[i]
            pathLenBark += stepDist
            if (stepDist > maxSingleStepBark) {
                maxSingleStepBark = stepDist
                maxStepIdx = i
            }
        }
        val prevNeighborStep = if (maxStepIdx > effStartIdx) stepDists[maxStepIdx - 1] else 0f
        val nextNeighborStep = if (maxStepIdx < effEndIdx - 1) stepDists[maxStepIdx + 1] else 0f
        val isStepArtifact = pathLenBark > 0.60f &&
            maxSingleStepBark >= 0.85f &&
            (maxSingleStepBark / pathLenBark) >= 0.60f &&
            prevNeighborStep < 0.18f &&
            nextNeighborStep < 0.18f

        // Reject pure CV consonant-release transitions followed by a dead-flat monophthong body (e.g. ba/du/ge/shan)
        val isCvReleaseOnly = lateSpan38Bark < 0.36f && coreSpanBark < 0.55f

        val robustOnsetF1 = smoothF1[effStartIdx]
        val robustOnsetF2 = smoothF2[effStartIdx]
        val robustTargetF1 = smoothF1[effEndIdx]
        val robustTargetF2 = smoothF2[effEndIdx]
        val deltaF1Hz = abs(robustTargetF1 - robustOnsetF1)
        val deltaF2Hz = abs(robustTargetF2 - robustOnsetF2)
        val f2TotalSweepBark = abs(b2End - b2Start)

        // Reject monophthong + nasal coda drop:
        // - Classic rule: steady vowel across [0..4], then F1 drops into nasal murmur <= 355Hz
        // - Neural-enhanced guard: catches residual nasalization on short nasal rimes (an/ang/en/eng)
        //   without requiring f2TotalSweepBark < 0.90f or robustTargetF1 <= 355Hz, while preserving medial glides
        val classicNasalCodaDrop = earlySpan04Bark < 0.80f &&
            robustTargetF1 <= 355 &&
            (smoothF1[4] - robustTargetF1) >= 140 &&
            f2TotalSweepBark < 0.90f
        val tailNScoreRising = (anchorNScore[lastIdx] > anchorNScore[lastIdx - 2] + 0.04f &&
            anchorNScore[lastIdx] >= 0.25f) ||
            (maxOf(anchorNScore[6], anchorNScore[7], anchorNScore[8]) >= 0.38f &&
                (anchorNScore[6] + anchorNScore[7] + anchorNScore[8]) / 3f >
                (anchorNScore[1] + anchorNScore[2] + anchorNScore[3]) / 3f + 0.08f)
        val neuralNasalCodaDrop = neuralApplied &&
            hasNasalCoda &&
            tailNScoreRising &&
            earlySpan04Bark < 0.85f &&
            (smoothF1[4] - robustTargetF1) >= 90
        val isNasalCodaDrop = classicNasalCodaDrop || neuralNasalCodaDrop

        // Linguistically grounded Close-Open-Close Arch Triphthong detection (iao, iou, uai, uei):
        // Prevents curved monotonic diphthongs (ai, ei, ou, ua) and nasal codas from falsely triggering TRIPHTHONG!
        val intStart = maxOf(2, effStartIdx + 1)
        val intEnd = minOf(6, effEndIdx - 1)
        var inflectIdx = anchorCount / 2
        if (intStart <= intEnd) {
            var bestF1 = -1
            for (i in intStart..intEnd) {
                if (smoothF1[i] > bestF1) {
                    bestF1 = smoothF1[i]
                    inflectIdx = i
                }
            }
        }
        val f1RiseIn = smoothF1[inflectIdx] - robustOnsetF1
        val f1FallOut = smoothF1[inflectIdx] - robustTargetF1
        val b1RiseIn = b1Arr[inflectIdx] - b1Start
        val b1FallOut = b1Arr[inflectIdx] - b1End
        val leg1ChordBark = hypot(b1Arr[inflectIdx] - b1Start, b2Arr[inflectIdx] - b2Start)
        val leg2ChordBark = hypot(b1End - b1Arr[inflectIdx], b2End - b2Arr[inflectIdx])
        val maxInflectionBark = pointToSegmentDistanceBark(
            px = b2Arr[inflectIdx], py = b1Arr[inflectIdx],
            x1 = b2Start, y1 = b1Start,
            x2 = b2End, y2 = b1End
        )
        val archSymmetry = minOf(f1RiseIn, f1FallOut).toFloat() / maxOf(1, maxOf(f1RiseIn, f1FallOut)).toFloat()

        val isWideArchTriphthong = f1RiseIn >= 115 &&
            f1FallOut >= 115 &&
            archSymmetry >= 0.30f &&
            b1RiseIn >= 0.55f &&
            b1FallOut >= 0.55f &&
            leg1ChordBark >= 1.15f &&
            leg2ChordBark >= 1.15f &&
            maxInflectionBark >= 0.72f &&
            pathLenBark >= 2.80f &&
            f2TotalSweepBark >= 2.00f

        val isSweepArchTriphthong = f2TotalSweepBark >= 3.00f &&
            f1RiseIn >= 40 &&
            f1FallOut >= 40 &&
            archSymmetry >= 0.25f &&
            leg1ChordBark >= 1.25f &&
            leg2ChordBark >= 1.25f &&
            pathLenBark >= 3.60f

        val isGenuineTriphthong = voicedDurMs >= 115 &&
            !isStepArtifact &&
            !isCvReleaseOnly &&
            !isNasalCodaDrop &&
            (isWideArchTriphthong || isSweepArchTriphthong)

        val directnessRatio = if (pathLenBark > 0.05f) (rawNetSpanBark / pathLenBark).coerceIn(0f, 1f) else 1f
        // Coherent narrow front closing diphthong ([ei]/[eɪ]): F1 closes while F2 fronts monotonically into high-front [i]
        val isCoherentNarrowFrontClosingDiphthong = rawDb1 <= -0.40f &&
            rawDb2 >= 0.40f &&
            effectiveNetSpanBark >= 0.70f &&
            coreSpan17Bark >= 0.52f &&
            coreSpanBark >= 0.40f &&
            directnessRatio >= 0.82f &&
            deltaF1Hz >= 50 &&
            deltaF2Hz >= 150 &&
            robustTargetF2 >= 1950

        val isGenuineDiphthong = voicedDurMs >= 75 &&
            !isStepArtifact &&
            !isCvReleaseOnly &&
            !isNasalCodaDrop &&
            (
                (effectiveNetSpanBark >= 1.32f &&
                    coreSpan17Bark >= 0.75f &&
                    coreSpanBark >= 0.42f &&
                    directnessRatio >= 0.45f &&
                    (deltaF1Hz >= 100 || deltaF2Hz >= 230)) ||
                (effectiveNetSpanBark >= 1.05f &&
                    coreSpan17Bark >= 0.65f &&
                    coreSpanBark >= 0.45f &&
                    directnessRatio >= 0.68f &&
                    (deltaF1Hz >= 90 || deltaF2Hz >= 180)) ||
                isCoherentNarrowFrontClosingDiphthong
            )

        val vowelType = when {
            isGenuineTriphthong -> VowelGlideType.TRIPHTHONG
            isGenuineDiphthong -> VowelGlideType.DIPHTHONG
            else -> VowelGlideType.MONOPHTHONG
        }

        // Steady-state median of central 5 anchors ([1..5] de-nasalized front-mid when nasal coda detected, else [2..6])
        val midIndices = if (neuralApplied && hasNasalCoda) listOf(1, 2, 3, 4, 5) else listOf(2, 3, 4, 5, 6)
        val medF1 = midIndices.map { smoothF1[it] }.sorted()[2]
        val medF2 = midIndices.map { smoothF2[it] }.sorted()[2]
        val medF3 = midIndices.map { smoothF3[it] }.sorted()[2]

        val onsetF1: Int
        val onsetF2: Int
        val nucleusF1: Int
        val nucleusF2: Int
        val nucleusF3: Int
        val targetF1: Int
        val targetF2: Int
        val reportedGlideSpan: Float

        when (vowelType) {
            VowelGlideType.MONOPHTHONG -> {
                onsetF1 = medF1
                onsetF2 = medF2
                nucleusF1 = medF1
                nucleusF2 = medF2
                nucleusF3 = medF3
                targetF1 = medF1
                targetF2 = medF2
                reportedGlideSpan = effectiveNetSpanBark
            }
            VowelGlideType.DIPHTHONG -> {
                onsetF1 = robustOnsetF1
                onsetF2 = robustOnsetF2
                nucleusF1 = smoothF1[anchorCount / 2]
                nucleusF2 = smoothF2[anchorCount / 2]
                nucleusF3 = smoothF3[anchorCount / 2]
                targetF1 = robustTargetF1
                targetF2 = robustTargetF2
                reportedGlideSpan = rawNetSpanBark
            }
            VowelGlideType.TRIPHTHONG -> {
                onsetF1 = robustOnsetF1
                onsetF2 = robustOnsetF2
                nucleusF1 = smoothF1[inflectIdx]
                nucleusF2 = smoothF2[inflectIdx]
                nucleusF3 = smoothF3[inflectIdx]
                targetF1 = robustTargetF1
                targetF2 = robustTargetF2
                reportedGlideSpan = pathLenBark
            }
        }

        // Angle in IPA vowel chart screen space (left = higher F2, down = higher F1)
        val chartDx = -(b2End - b2Start)
        val chartDy = (b1End - b1Start)
        val angleDeg = Math.toDegrees(atan2(chartDy.toDouble(), chartDx.toDouble())).toFloat()

        val summary = when (vowelType) {
            VowelGlideType.MONOPHTHONG -> {
                val reg = PhoneticScaleUtils.describeArticulatoryRegion(nucleusF1, nucleusF2)
                S.acoustics.formantSteadyNucleusFormat.withArgs("reg" to reg, "f1" to nucleusF1, "f2" to nucleusF2)
            }
            VowelGlideType.DIPHTHONG -> {
                val rStart = PhoneticScaleUtils.describeArticulatoryRegion(onsetF1, onsetF2)
                val rEnd = PhoneticScaleUtils.describeArticulatoryRegion(targetF1, targetF2)
                S.acoustics.diphthongGlideSummaryFormat.withArgs(
                    "start" to rStart,
                    "end" to rEnd,
                    "span" to String.format(java.util.Locale.US, "%.1f", reportedGlideSpan)
                )
            }
            VowelGlideType.TRIPHTHONG -> {
                val rStart = PhoneticScaleUtils.describeArticulatoryRegion(onsetF1, onsetF2)
                val rMid = PhoneticScaleUtils.describeArticulatoryRegion(nucleusF1, nucleusF2)
                val rEnd = PhoneticScaleUtils.describeArticulatoryRegion(targetF1, targetF2)
                S.acoustics.triphthongInflectionSummaryFormat.withArgs(
                    "start" to rStart,
                    "mid" to rMid,
                    "end" to rEnd,
                    "span" to String.format(java.util.Locale.US, "%.1f", reportedGlideSpan)
                )
            }
        }

        return SyllableFormantTrajectory(
            syllableIndex = syllableIndex,
            syllableLabel = syllableLabel,
            vowelType = vowelType,
            anchors = anchorFrames,
            onsetF1 = onsetF1,
            onsetF2 = onsetF2,
            nucleusF1 = nucleusF1,
            nucleusF2 = nucleusF2,
            nucleusF3 = nucleusF3,
            targetF1 = targetF1,
            targetF2 = targetF2,
            barkGlideSpan = if (reportedGlideSpan.isFinite()) reportedGlideSpan else 0f,
            trajectoryAngleDeg = if (angleDeg.isFinite()) angleDeg else 0f,
            trajectorySummary = summary
        )
    }

    /**
     * Lazy-evaluated Praat-style Wideband Spectrogram (0..5000 Hz, ~6ms Gaussian window, 512-pt FFT)
     * paired with time-aligned F0 track and dense Formant (F1/F2/F3) track for single-word verification.
     * Strictly loads unmodified raw PCM wrapped as [RawFieldPcm].
     */
    fun extractWidebandSpectrogram(
        file: File?,
        speakerGender: String?,
        pitchRange: Pair<Float, Float>? = null
    ): WidebandSpectrogramData? {
        if (file == null || !file.exists() || file.length() <= 44L) return null
        val normGender = speakerGender?.trim() ?: ""
        val cacheKey = "${file.absolutePath}_${file.lastModified()}_${file.length()}_${normGender}_${pitchRange?.first?.toInt() ?: 0}_${pitchRange?.second?.toInt() ?: 0}"
        spectrogramCache[cacheKey]?.let { return it }

        val decoded = WavPcmDecoder.decodeMonoFloat(file) ?: return null
        val sampleRate = decoded.header.sampleRate.coerceIn(8000, 192000)
        val rawSamples = decoded.samples
        val specData = extractWidebandSpectrogram(
            pcm = RawFieldPcm(rawSamples),
            sampleRate = sampleRate,
            speakerGender = speakerGender,
            pitchRange = pitchRange
        ) ?: return null

        if (spectrogramCache.size > 16) spectrogramCache.clear()
        spectrogramCache[cacheKey] = specData
        return specData
    }

    /**
     * Type-safe in-memory Wideband Spectrogram extractor locked to [RawFieldPcm] so
     * [AuxDenoisedPcm] can never contaminate broadband spectral or formant overlays.
     */
    fun extractWidebandSpectrogram(
        pcm: RawFieldPcm,
        sampleRate: Int,
        speakerGender: String?,
        pitchRange: Pair<Float, Float>? = null
    ): WidebandSpectrogramData? {
        val rawSamples = pcm.samples
        val safeRate = sampleRate.coerceIn(8000, 192000)
        if (rawSamples.size < 512) return null
        return extractWidebandSpectrogramImpl(
            pcm = rawSamples,
            sampleRate = safeRate,
            speakerGender = speakerGender,
            pitchRange = pitchRange
        )
    }

    private fun extractWidebandSpectrogramImpl(
        pcm: FloatArray,
        sampleRate: Int,
        speakerGender: String?,
        pitchRange: Pair<Float, Float>? = null
    ): WidebandSpectrogramData? {
        if (pcm.size < 512) return null

        val totalSec = pcm.size.toFloat() / sampleRate.toFloat()

        // Locate active speech window via block RMS so silence padding doesn't squash the syllable
        val blockSize = (sampleRate * 0.020).roundToInt().coerceAtLeast(256)
        val numBlocks = (pcm.size / blockSize).coerceAtLeast(1)
        val blockRms = FloatArray(numBlocks)
        var maxRms = 1e-5f
        for (b in 0 until numBlocks) {
            val s0 = b * blockSize
            val s1 = ((b + 1) * blockSize).coerceAtMost(pcm.size)
            var sq = 0.0
            for (i in s0 until s1) {
                val sample = pcm[i]
                if (sample.isFinite()) sq += sample * sample
            }
            val r = sqrt(sq / (s1 - s0).coerceAtLeast(1)).toFloat()
            blockRms[b] = if (r.isFinite()) r else 0f
            if (blockRms[b] > maxRms) maxRms = blockRms[b]
        }
        val physBuf = FloatArray(numBlocks)
        var physCount = 0
        for (b in 0 until numBlocks) {
            val v = blockRms[b]
            if (v.isFinite() && v > 1.5e-4f) {
                physBuf[physCount++] = v
            }
        }
        if (physCount == 0) {
            for (b in 0 until numBlocks) {
                physBuf[b] = blockRms[b]
            }
            physCount = numBlocks
        }
        java.util.Arrays.sort(physBuf, 0, physCount)
        val floorCount = (physCount * 0.2).toInt().coerceAtLeast(1)
        var floorSum = 0.0
        for (i in 0 until floorCount) floorSum += physBuf[i]
        val floorRmsRaw = (floorSum / floorCount).toFloat()
        val floorRms = if (floorRmsRaw.isFinite()) floorRmsRaw else 0f
        val vadThresh = maxOf(floorRms * 2.4f, maxRms * 0.09f, 0.0025f)

        val firstBlk = blockRms.indexOfFirst { it >= vadThresh }.takeIf { it >= 0 } ?: 0
        val lastBlk = blockRms.indexOfLast { it >= vadThresh }.takeIf { it >= firstBlk } ?: (numBlocks - 1)

        val speechStartSample = (firstBlk * blockSize).coerceAtLeast(0)
        val speechEndSample = ((lastBlk + 1) * blockSize).coerceAtMost(pcm.size)

        val marginSamples = (sampleRate * 0.065f).roundToInt()
        val viewStartSample = (speechStartSample - marginSamples).coerceAtLeast(0)
        val viewEndSample = (speechEndSample + marginSamples).coerceAtMost(pcm.size)
        val viewSamples = (viewEndSample - viewStartSample).coerceAtLeast(512)

        // Wideband ~6.2ms Gaussian window (resolves glottal pulses + crisp dark formant bars)
        // Adaptive FFT size keeps frequency step <= 90 Hz across 8..192 kHz recordings
        val winSamples = (sampleRate * 0.0062f).roundToInt().coerceIn(64, 2048)
        val targetFftMin = maxOf(512, winSamples, ceil(sampleRate / 90.0).toInt())
        var fftSize = 512
        while (fftSize < targetFftMin && fftSize < 4096) fftSize = fftSize shl 1
        val targetMaxFreqHz = minOf(5000, sampleRate / 2 - 100).coerceAtLeast(1000)
        val freqBins = ((targetMaxFreqHz.toDouble() / sampleRate.toDouble()) * fftSize).roundToInt().coerceIn(24, fftSize / 2)
        val renderedMaxFreqHz = (((freqBins - 1).coerceAtLeast(1) * sampleRate.toDouble()) / fftSize.toDouble())
            .roundToInt().coerceAtLeast(1000)

        val timeCols = 168
        val rawDbGrid = FloatArray(timeCols * freqBins)
        val preAlpha = exp(-2.0 * Math.PI * 50.0 / sampleRate).toFloat()

        val gaussWin = DoubleArray(winSamples) { n ->
            val x = (n - (winSamples - 1) / 2.0) / ((winSamples - 1) / 2.0)
            exp(-0.5 * (2.5 * x) * (2.5 * x))
        }

        val re = DoubleArray(fftSize)
        val im = DoubleArray(fftSize)
        var maxDb = -120f

        for (col in 0 until timeCols) {
            val centerSample = viewStartSample + ((viewSamples - 1) * col.toLong() / (timeCols - 1)).toInt()
            val halfWin = winSamples / 2
            java.util.Arrays.fill(re, 0.0)
            java.util.Arrays.fill(im, 0.0)

            for (n in 0 until winSamples) {
                val idx = (centerSample - halfWin + n).coerceIn(0, pcm.size - 1)
                val prevIdx = (idx - 1).coerceAtLeast(0)
                val pre = pcm[idx] - preAlpha * pcm[prevIdx]
                re[n] = pre * gaussWin[n]
            }

            fftRadix2(re, im, fftSize)

            val colOffset = col * freqBins
            for (b in 0 until freqBins) {
                val magSq = (re[b] * re[b] + im[b] * im[b]).coerceAtLeast(1e-12)
                val db = (10.0 * log10(magSq)).toFloat()
                rawDbGrid[colOffset + b] = db
                if (db > maxDb) maxDb = db
            }
        }

        // Praat standard 48 dB dynamic range compression into [0..1]
        val dynamicRangeDb = 48f
        val floorDb = maxDb - dynamicRangeDb
        val normGrid = FloatArray(rawDbGrid.size) { idx ->
            ((rawDbGrid[idx] - floorDb) / dynamicRangeDb).coerceIn(0f, 1f)
        }

        // Dense F0 track across [viewStartSample..viewEndSample]
        val normGender = speakerGender?.trim() ?: ""
        val minF0 = if (pitchRange != null && pitchRange.first > 40f) {
            (pitchRange.first * 0.72f).coerceAtLeast(60f)
        } else if (normGender == "女") 115f else 72f
        val maxF0 = if (pitchRange != null && pitchRange.second > 60f) {
            (pitchRange.second * 1.28f).coerceAtMost(520f)
        } else if (normGender == "男") 320f else 460f

        val pitchSteps = 72
        val pitchTimes = FloatArray(pitchSteps)
        val rawPitchTrack = FloatArray(pitchSteps)
        val acfWin = (sampleRate * 0.024f).roundToInt().coerceIn(256, 8192)
        val minLag = (sampleRate / maxF0).toInt().coerceAtLeast(20)
        val maxLag = (sampleRate / minF0).toInt().coerceAtMost(acfWin - 2)
        val corrLen = acfWin + maxLag.coerceAtLeast(0)
        var pitchNfft = 256
        while (pitchNfft < corrLen) pitchNfft = pitchNfft shl 1
        val aRe = DoubleArray(pitchNfft)
        val aIm = DoubleArray(pitchNfft)
        val bRe = DoubleArray(pitchNfft)
        val bIm = DoubleArray(pitchNfft)
        val cumSq = DoubleArray(corrLen + 1)
        val lagSpan = (maxLag - minLag).coerceAtLeast(1).toFloat()

        for (s in 0 until pitchSteps) {
            val center = viewStartSample + ((viewSamples - 1) * s.toLong() / (pitchSteps - 1)).toInt()
            pitchTimes[s] = center.toFloat() / sampleRate.toFloat()
            val start = (center - acfWin / 2).coerceIn(0, (pcm.size - acfWin).coerceAtLeast(0))
            if (minLag > maxLag || start + acfWin + maxLag >= pcm.size) continue

            var sq = 0.0
            var zc = 0
            for (i in 0 until acfWin) {
                val v = pcm[start + i]
                sq += v * v
                if (i > 0 && (v >= 0f) != (pcm[start + i - 1] >= 0f)) zc++
            }
            val rms = sqrt(sq / acfWin).toFloat()
            val zcrHz = zc.toFloat() * sampleRate / (2.0f * acfWin)
            if (!rms.isFinite() || rms < vadThresh * 0.70f || zcrHz > 5950f) continue

            java.util.Arrays.fill(aRe, acfWin, pitchNfft, 0.0)
            java.util.Arrays.fill(aIm, 0.0)
            java.util.Arrays.fill(bRe, corrLen, pitchNfft, 0.0)
            java.util.Arrays.fill(bIm, 0.0)
            cumSq[0] = 0.0
            for (i in 0 until corrLen) {
                val raw = pcm[start + i].toDouble()
                val v = if (raw.isFinite()) raw else 0.0
                if (i < acfWin) aRe[i] = v
                bRe[i] = v
                cumSq[i + 1] = cumSq[i] + v * v
            }

            fftRadix2(aRe, aIm, pitchNfft)
            fftRadix2(bRe, bIm, pitchNfft)
            for (k in 0 until pitchNfft) {
                val ar = aRe[k]
                val ai = aIm[k]
                val br = bRe[k]
                val bi = bIm[k]
                aRe[k] = ar * br + ai * bi
                aIm[k] = ar * bi - ai * br
            }
            fftRadix2(aRe, aIm, pitchNfft, inverse = true)

            val denL = cumSq[acfWin]
            var bestLag = -1
            var bestScore = -1f
            var rawBest = 0f
            for (lag in minLag..maxLag) {
                val denR = (cumSq[lag + acfWin] - cumSq[lag]).coerceAtLeast(0.0)
                val denom = sqrt(denL * denR)
                val r = if (denom > 1e-7) (aRe[lag] / denom).toFloat() else 0f
                val penalty = 0.09f * (lag - minLag).toFloat() / lagSpan
                if (r > 0.50f && r - penalty > bestScore) {
                    bestScore = r - penalty
                    bestLag = lag
                    rawBest = r
                }
            }
            if (bestLag > 0 && rawBest > 0.50f) {
                var refinedLag = bestLag.toDouble()
                if (bestLag in (minLag + 1)..(maxLag - 1)) {
                    val y1 = normalizedCorrAt(aRe, cumSq, denL, acfWin, bestLag - 1)
                    val y2 = normalizedCorrAt(aRe, cumSq, denL, acfWin, bestLag)
                    val y3 = normalizedCorrAt(aRe, cumSq, denL, acfWin, bestLag + 1)
                    val curvature = 2.0 * y2 - y1 - y3
                    if (curvature > 1e-9) {
                        val delta = ((y3 - y1) / (2.0 * curvature)).coerceIn(-0.5, 0.5)
                        refinedLag += delta
                    }
                }
                val f0 = (sampleRate.toDouble() / refinedLag).toFloat()
                if (f0 in minF0..maxF0) rawPitchTrack[s] = f0
            }
        }

        // De-octave the entire raw pitch track first, then apply endpoint-safe 3-point median filtering
        val validF0s = rawPitchTrack.filter { it > 0f }.sorted()
        val medF0 = if (validF0s.isNotEmpty()) validF0s[validF0s.size / 2] else (if (normGender == "女") 210f else 135f)
        val deOctTrack = FloatArray(pitchSteps) { idx ->
            val v = rawPitchTrack[idx]
            when {
                v <= 0f -> 0f
                v > medF0 * 1.70f -> v * 0.5f
                v < medF0 * 0.56f -> v * 2.0f
                else -> v
            }
        }
        val cleanPitchTrack = FloatArray(pitchSteps) { idx ->
            val v = deOctTrack[idx]
            if (v <= 0f) {
                0f
            } else {
                val neighbors = ArrayList<Float>(3)
                for (d in -1..1) {
                    val ni = idx + d
                    if (ni in 0 until pitchSteps) {
                        val nv = deOctTrack[ni]
                        if (nv > 0f) neighbors.add(nv)
                    }
                }
                neighbors.sort()
                when (neighbors.size) {
                    3 -> neighbors[1]
                    2 -> (neighbors[0] + neighbors[1]) * 0.5f
                    else -> v
                }
            }
        }

        // Dense formant track across active speech region (up to 15 Viterbi-smoothed frames)
        val denseFormants = extractDenseFormantOverlay(
            pcm = pcm,
            speechStart = speechStartSample,
            speechEnd = speechEndSample,
            sampleRate = sampleRate,
            medianF0 = medF0,
            isHighRegister = medF0 >= 170f || normGender == "女",
            isMidRegister = medF0 in 140f..185f
        )

        val coreStartSec = ((speechStartSample + (speechEndSample - speechStartSample) * 0.16f) / sampleRate.toFloat())
        val coreEndSec = ((speechStartSample + (speechEndSample - speechStartSample) * 0.82f) / sampleRate.toFloat())

        return WidebandSpectrogramData(
            durationSec = totalSec,
            windowStartSec = viewStartSample.toFloat() / sampleRate.toFloat(),
            windowEndSec = viewEndSample.toFloat() / sampleRate.toFloat(),
            coreStartSec = coreStartSec,
            coreEndSec = coreEndSec,
            maxFreqHz = renderedMaxFreqHz,
            timeCols = timeCols,
            freqBins = freqBins,
            normalizedDbGrid = normGrid,
            pitchTrackTimeSec = pitchTimes,
            pitchTrackHz = cleanPitchTrack,
            formantTrackPoints = denseFormants
        )
    }

    private fun extractDenseFormantOverlay(
        pcm: FloatArray,
        speechStart: Int,
        speechEnd: Int,
        sampleRate: Int,
        medianF0: Float,
        isHighRegister: Boolean,
        isMidRegister: Boolean
    ): List<FormantAnchorFrame> {
        val segLen = speechEnd - speechStart
        val minSegSamples = (sampleRate * 0.023).roundToInt().coerceAtLeast(256)
        if (segLen < minSegSamples || sampleRate < 8000) return emptyList()

        val targetFs = if (isHighRegister) 11025.0 else 10000.0
        val resampled = resampleForLpc(pcm, speechStart, speechEnd, sampleRate, targetFs)
        val decimated = resampled.samples
        val decLen = decimated.size
        val fsLpc = resampled.fsLpc.roundToInt().coerceAtLeast(4000)
        val stepSamples = resampled.stepSamples
        val winLen = (fsLpc * 0.025).roundToInt().coerceIn(128, 512)
        if (decLen < winLen + 8) return emptyList()

        val numPts = 15
        val preEmphAlpha = exp(-2.0 * Math.PI * 50.0 / fsLpc)
        val baseOrder = if (isHighRegister) 10 else 11
        val order = (if (fsLpc > 12500) (fsLpc / 1000.0).roundToInt() + 2 else baseOrder)
            .coerceIn(baseOrder, 22)

        var maxRms = 1e-6
        val frameRms = DoubleArray(numPts)
        val frameZcrHz = DoubleArray(numPts)
        val starts = IntArray(numPts) { idx ->
            val frac = 0.10 + 0.80 * (idx.toDouble() / (numPts - 1.0))
            ((decLen - winLen) * frac).roundToInt().coerceIn(0, decLen - winLen)
        }

        for (i in 0 until numPts) {
            val st = starts[i]
            var sq = 0.0
            var zc = 0
            for (k in 0 until winLen) {
                val v = decimated[st + k]
                sq += v * v
                if (k > 0 && (v >= 0.0) != (decimated[st + k - 1] >= 0.0)) zc++
            }
            frameRms[i] = sqrt(sq / winLen)
            frameZcrHz[i] = zc.toDouble() * fsLpc / (2.0 * winLen)
            if (frameRms[i] > maxRms) maxRms = frameRms[i]
        }

        val candLists = ArrayList<List<AnchorTupleCand>>()
        val validIndices = ArrayList<Int>()
        for (i in 0 until numPts) {
            if (frameRms[i] >= maxRms * 0.18 && frameZcrHz[i] <= 1380.0) {
                val cands = extractFrameFormantTuples(
                    decimated = decimated,
                    frameStart = starts[i],
                    winLen = winLen,
                    fsLpc = fsLpc,
                    preEmphAlpha = preEmphAlpha,
                    order = order,
                    syllableMeanF0 = medianF0,
                    isHighRegister = isHighRegister,
                    isMidRegister = isMidRegister
                )
                if (cands.isNotEmpty()) {
                    candLists.add(cands)
                    validIndices.add(i)
                }
            }
        }
        if (candLists.isEmpty()) return emptyList()

        val chosen = solveViterbiFormantTrack(candLists)
        return chosen.mapIndexed { k, tup ->
            val origIdx = validIndices[k]
            val centerOffset = (starts[origIdx] + winLen / 2) * stepSamples
            FormantAnchorFrame(
                normPos = (centerOffset.toFloat() / segLen.toFloat()).coerceIn(0f, 1f),
                timeSec = ((speechStart + centerOffset) / sampleRate.toDouble()).toFloat(),
                f1Hz = tup.f1,
                f2Hz = tup.f2,
                f3Hz = tup.f3,
                confidence = (frameRms[origIdx] / maxRms).toFloat().coerceIn(0.2f, 1f)
            )
        }
    }

    /**
     * Solves all complex poles z_i of the LPC inverse filter polynomial
     * P(z) = z^p - a[1]*z^{p-1} - ... - a[p] = 0 via simultaneous Durand-Kerner iteration.
     * Complex root solving separates closely-spaced resonances (e.g. back rounded [u, o, ɑ])
     * even when their spectral envelopes merge into a single peak.
     */
    private fun solveLpcComplexPolesDurandKerner(
        a: DoubleArray,
        order: Int,
        fsLpc: Int
    ): List<FormantPeakCand> {
        if (order < 4) return emptyList()
        val rootsRe = DoubleArray(order)
        val rootsIm = DoubleArray(order)
        val initRadius = 0.885
        for (k in 0 until order) {
            val angle = 2.0 * Math.PI * (k + 0.37) / order.toDouble()
            rootsRe[k] = initRadius * cos(angle)
            rootsIm[k] = initRadius * sin(angle)
        }

        val maxIter = 52
        for (iter in 0 until maxIter) {
            var maxDeltaSq = 0.0
            for (i in 0 until order) {
                val zRe = rootsRe[i]
                val zIm = rootsIm[i]

                // Horner evaluation of P(z) = z^p - a[1]*z^{p-1} - ... - a[p]
                var pRe = 1.0
                var pIm = 0.0
                for (m in 1..order) {
                    val nextRe = pRe * zRe - pIm * zIm - a[m]
                    val nextIm = pRe * zIm + pIm * zRe
                    pRe = nextRe
                    pIm = nextIm
                }

                // Denominator product prod_{j != i} (z_i - z_j)
                var dRe = 1.0
                var dIm = 0.0
                for (j in 0 until order) {
                    if (j == i) continue
                    var diffRe = zRe - rootsRe[j]
                    var diffIm = zIm - rootsIm[j]
                    if (abs(diffRe) < 1e-12 && abs(diffIm) < 1e-12) {
                        diffRe = 1e-7 * (i - j)
                        diffIm = 1e-7
                    }
                    val nextDRe = dRe * diffRe - dIm * diffIm
                    val nextDIm = dRe * diffIm + dIm * diffRe
                    dRe = nextDRe
                    dIm = nextDIm
                }

                val dMagSq = dRe * dRe + dIm * dIm
                if (dMagSq <= 1e-24 || !dMagSq.isFinite()) continue
                val stepRe = (pRe * dRe + pIm * dIm) / dMagSq
                val stepIm = (pIm * dRe - pRe * dIm) / dMagSq
                rootsRe[i] -= stepRe
                rootsIm[i] -= stepIm
                val deltaSq = stepRe * stepRe + stepIm * stepIm
                if (deltaSq > maxDeltaSq) maxDeltaSq = deltaSq
            }
            if (maxDeltaSq < 1e-16) break
        }

        val poles = ArrayList<FormantPeakCand>(order / 2 + 1)
        for (i in 0 until order) {
            val re = rootsRe[i]
            val im = rootsIm[i]
            if (!re.isFinite() || !im.isFinite() || im <= 1e-4) continue
            val radius = hypot(re, im)
            if (radius !in 0.52..0.9995) continue

            val theta = atan2(im, re)
            if (!theta.isFinite()) continue
            val freqHz = safeRoundToInt(theta * fsLpc / (2.0 * Math.PI), 0)
            if (freqHz !in 185..4350) continue
            val bandwidthHz = (-ln(radius) * fsLpc / Math.PI).coerceAtLeast(28.0)
            if (bandwidthHz > 740.0) continue

            var aRe = 1.0
            var aIm = 0.0
            for (k in 1..order) {
                aRe -= a[k] * cos(theta * k)
                aIm += a[k] * sin(theta * k)
            }
            val magSq = (aRe * aRe + aIm * aIm).coerceAtLeast(1e-10)
            val powerDb = 10.0 * log10(1.0 / magSq)
            val sharpnessProminence = (14.0 * (1.0 - (bandwidthHz / 740.0).coerceIn(0.0, 1.0))).coerceAtLeast(1.0)
            poles.add(FormantPeakCand(freqHz, bandwidthHz, powerDb, sharpnessProminence))
        }

        return poles.sortedBy { it.freqHz }
    }

    internal class ResampledLpcBuffer(
        val samples: DoubleArray,
        val fsLpc: Double,
        val stepSamples: Double
    )

    /**
     * Downsamples `[startIdx, endIdx)` into the canonical Praat LPC rate (`targetFs` ≈ 10–11.025 kHz).
     * Uses fast integer Blackman-sinc decimation when integer division already lands `<= 12.5 kHz`
     * (e.g. 22.05/44.1/48/96/192 kHz), and 64-phase polyphase Blackman-sinc resampling for non-integer
     * ratios above 12.5 kHz (notably 16 kHz -> 10/11.025 kHz) so LPC poles never starve or overfit.
     */
    internal fun resampleForLpc(
        pcm: FloatArray,
        startIdx: Int,
        endIdx: Int,
        sampleRate: Int,
        targetFs: Double
    ): ResampledLpcBuffer {
        val safeStart = startIdx.coerceIn(0, pcm.size)
        val safeEnd = endIdx.coerceIn(safeStart, pcm.size)
        val segLen = safeEnd - safeStart
        if (segLen <= 0 || pcm.isEmpty() || sampleRate <= 0 || !targetFs.isFinite() || targetFs <= 0.0) {
            return ResampledLpcBuffer(DoubleArray(0), sampleRate.toDouble().coerceAtLeast(4000.0), 1.0)
        }
        val decimation = floor(sampleRate.toDouble() / targetFs).toInt().coerceIn(1, 20)
        val intFs = sampleRate.toDouble() / decimation
        if (intFs <= 12500.0) {
            val decLen = segLen / decimation
            val out = DoubleArray(decLen)
            if (decimation >= 2) {
                val firTaps = (decimation * 6 + 1).coerceIn(21, 101)
                val firHalf = firTaps / 2
                val fir = getOrDesignBlackmanSincLowpass(decimation, firTaps)
                for (i in 0 until decLen) {
                    val center = safeStart + i * decimation
                    var acc = 0.0
                    for (t in -firHalf..firHalf) {
                        val idx = (center + t).coerceIn(0, pcm.size - 1)
                        acc += pcm[idx] * fir[t + firHalf]
                    }
                    out[i] = acc
                }
            } else {
                for (i in 0 until decLen) {
                    out[i] = pcm[(safeStart + i).coerceIn(0, pcm.size - 1)].toDouble()
                }
            }
            return ResampledLpcBuffer(out, intFs, decimation.toDouble())
        }

        val step = sampleRate.toDouble() / targetFs
        val decLen = floor(segLen / step).toInt()
        if (decLen <= 0) {
            return ResampledLpcBuffer(DoubleArray(0), targetFs, step)
        }
        val out = DoubleArray(decLen)
        val polyphase = getOrDesignPolyphaseTable(sampleRate, targetFs)
        val firHalf = polyphase.firHalf
        val numPhases = polyphase.numPhases
        val phaseTable = polyphase.phaseTable
        for (i in 0 until decLen) {
            val c = safeStart + i * step
            val base = floor(c).toInt()
            val pIdx = ((c - base) * numPhases).roundToInt().coerceIn(0, numPhases)
            val taps = phaseTable[pIdx]
            var acc = 0.0
            for (t in -firHalf..firHalf) {
                val idx = (base + t).coerceIn(0, pcm.size - 1)
                acc += pcm[idx] * taps[t + firHalf]
            }
            out[i] = acc
        }
        return ResampledLpcBuffer(out, targetFs, step)
    }

    private fun getOrDesignBlackmanSincLowpass(decimation: Int, numTaps: Int): DoubleArray {
        if (decimation <= 0 || numTaps <= 0) {
            return designBlackmanSincLowpass(decimation, numTaps)
        }
        val key = BlackmanSincCacheKey(decimation, numTaps)
        blackmanSincLowpassCache[key]?.let { return it }
        val computed = designBlackmanSincLowpass(decimation, numTaps)
        synchronized(blackmanSincLowpassCache) {
            blackmanSincLowpassCache[key]?.let { return it }
            if (blackmanSincLowpassCache.size < MAX_RESAMPLER_FILTER_CACHE_ENTRIES) {
                blackmanSincLowpassCache[key] = computed
            }
        }
        return computed
    }

    private fun getOrDesignPolyphaseTable(sampleRate: Int, targetFs: Double): PolyphaseFilterTable {
        if (sampleRate <= 0 || !targetFs.isFinite() || targetFs <= 0.0) {
            return designPolyphaseTable(sampleRate, targetFs)
        }
        val key = PolyphaseTableCacheKey(sampleRate, targetFs.toBits())
        polyphaseFilterTableCache[key]?.let { return it }
        val computed = designPolyphaseTable(sampleRate, targetFs)
        synchronized(polyphaseFilterTableCache) {
            polyphaseFilterTableCache[key]?.let { return it }
            if (polyphaseFilterTableCache.size < MAX_RESAMPLER_FILTER_CACHE_ENTRIES) {
                polyphaseFilterTableCache[key] = computed
            }
        }
        return computed
    }

    private fun designPolyphaseTable(sampleRate: Int, targetFs: Double): PolyphaseFilterTable {
        val step = sampleRate.toDouble() / targetFs
        val firHalf = ceil(step * 6.0).toInt().coerceIn(10, 40)
        val numTaps = 2 * firHalf + 1
        val fc = 0.45 / step
        val numPhases = 64
        val phaseTable = Array(numPhases + 1) { pIdx ->
            val phaseFrac = pIdx.toDouble() / numPhases
            val taps = DoubleArray(numTaps)
            var sum = 0.0
            for (t in -firHalf..firHalf) {
                val d = t - phaseFrac
                val u = (d + firHalf) / (2.0 * firHalf)
                if (u in 0.0..1.0) {
                    val sinc = if (abs(d) < 1e-9) 2.0 * fc else sin(2.0 * Math.PI * fc * d) / (Math.PI * d)
                    val w = 0.42 - 0.5 * cos(2.0 * Math.PI * u) + 0.08 * cos(4.0 * Math.PI * u)
                    val weight = sinc * w
                    taps[t + firHalf] = weight
                    sum += weight
                }
            }
            if (abs(sum) > 1e-12) {
                for (k in 0 until numTaps) taps[k] /= sum
            } else {
                taps[firHalf] = 1.0
            }
            taps
        }
        return PolyphaseFilterTable(firHalf = firHalf, numPhases = numPhases, phaseTable = phaseTable)
    }

    private fun designBlackmanSincLowpass(decimation: Int, numTaps: Int): DoubleArray {
        val fc = 0.45 / decimation.coerceAtLeast(1)
        val half = numTaps / 2
        val h = DoubleArray(numTaps)
        var sum = 0.0
        for (i in 0 until numTaps) {
            val n = i - half
            val sinc = if (n == 0) 2.0 * fc else sin(2.0 * Math.PI * fc * n) / (Math.PI * n)
            val w = 0.42 - 0.5 * cos(2.0 * Math.PI * i / (numTaps - 1).coerceAtLeast(1)) +
                0.08 * cos(4.0 * Math.PI * i / (numTaps - 1).coerceAtLeast(1))
            h[i] = sinc * w
            sum += h[i]
        }
        if (abs(sum) > 1e-12) {
            for (i in 0 until numTaps) h[i] /= sum
        }
        return h
    }

    /**
     * Exact Burg LPC algorithm (matching Praat's Sound: To Formant (burg)...).
     * Returns prediction coefficients a[1..order] in P(z) = z^p - a[1]*z^{p-1} - ... - a[p] convention.
     */
    private fun computeBurgLpcPredictionCoeffs(sig: DoubleArray, order: Int): Pair<DoubleArray, Int> {
        val n = sig.size
        val ef = sig.copyOf()
        val eb = sig.copyOf()
        val aBurg = DoubleArray(order + 1)
        val aPrev = DoubleArray(order + 1)
        aBurg[0] = 1.0
        var effOrder = 0

        for (m in 1..order) {
            var num = 0.0
            var den = 0.0
            for (i in m until n) {
                val f = ef[i]
                val b = eb[i - m]
                num += f * b
                den += f * f + b * b
            }
            if (!den.isFinite() || den <= 1e-12 || !num.isFinite()) break
            val rawK = -2.0 * num / den
            if (!rawK.isFinite()) break
            val k = rawK.coerceIn(-0.9995, 0.9995)
            for (j in 0 until m) aPrev[j] = aBurg[j]
            aBurg[m] = k
            for (j in 1 until m) {
                aBurg[j] = aPrev[j] + k * aPrev[m - j]
            }
            for (i in n - 1 downTo m) {
                val f = ef[i]
                val b = eb[i - m]
                ef[i] = f + k * b
                eb[i - m] = b + k * f
            }
            effOrder = m
        }

        // Convert to P(z) = z^p - a[1]*z^{p-1} - ... - a[p] for Durand-Kerner & envelope evaluation
        val aPred = DoubleArray(order + 1)
        for (j in 1..effOrder) aPred[j] = -aBurg[j]
        return aPred to effOrder
    }

    private fun extractFrameFormantTuples(
        decimated: DoubleArray,
        frameStart: Int,
        winLen: Int,
        fsLpc: Int,
        preEmphAlpha: Double,
        order: Int,
        syllableMeanF0: Float,
        isHighRegister: Boolean,
        isMidRegister: Boolean
    ): List<AnchorTupleCand> {
        // 50 Hz pre-emphasis + DC removal + Praat canonical Gaussian window exp(-12 * ((i - mid) / N)^2)
        val preBuf = DoubleArray(winLen)
        var meanSum = 0.0
        for (i in 0 until winLen) {
            val curr = decimated[frameStart + i]
            val prev = decimated[(frameStart + i - 1).coerceAtLeast(0)]
            val pre = curr - preEmphAlpha * prev
            preBuf[i] = pre
            meanSum += pre
        }
        val preMean = meanSum / winLen
        val sig = DoubleArray(winLen)
        val mid = (winLen - 1) * 0.5
        var energySq = 0.0
        for (i in 0 until winLen) {
            val x = (i - mid) / winLen.toDouble()
            val v = (preBuf[i] - preMean) * exp(-12.0 * x * x)
            sig[i] = v
            energySq += v * v
        }
        if (!energySq.isFinite() || energySq <= 1e-11) return emptyList()

        val (a, effectiveOrder) = computeBurgLpcPredictionCoeffs(sig, order)
        if (effectiveOrder < 4) return emptyList()

        val minFreq = 180
        val maxFreq = minOf(4200, (fsLpc * 0.48).toInt()).coerceAtLeast(minFreq + 64)
        val freqStep = 16
        val numBins = (maxFreq - minFreq) / freqStep + 1
        var lazyEnvPowerDb: DoubleArray? = null
        fun getEnvPowerDb(): DoubleArray {
            lazyEnvPowerDb?.let { return it }
            val env = DoubleArray(numBins)
            for (b in 0 until numBins) {
                val freq = minFreq + b * freqStep
                val omega = 2.0 * Math.PI * freq / fsLpc
                var re = 1.0
                var im = 0.0
                for (k in 1..effectiveOrder) {
                    re -= a[k] * cos(omega * k)
                    im += a[k] * sin(omega * k)
                }
                val magSq = (re * re + im * im).coerceAtLeast(1e-10)
                env[b] = 10.0 * log10(1.0 / magSq)
            }
            lazyEnvPowerDb = env
            return env
        }

        // Exact complex roots of the Burg LPC polynomial
        val peaks = solveLpcComplexPolesDurandKerner(a, effectiveOrder, fsLpc)

        // Praat Formant: Track-style monotonic pole-triple scoring (smooth Bark prior + bandwidth + skip penalty)
        val refF1 = if (isHighRegister) 560f else if (isMidRegister) 520f else 480f
        val refF2 = if (isHighRegister) 1700f else if (isMidRegister) 1580f else 1450f
        val refF3 = if (isHighRegister) 2880f else if (isMidRegister) 2680f else 2500f
        val rb1 = PhoneticScaleUtils.hzToBark(refF1).toDouble()
        val rb2 = PhoneticScaleUtils.hzToBark(refF2).toDouble()
        val rb3 = PhoneticScaleUtils.hzToBark(refF3).toDouble()

        val f1Min = if (isHighRegister) 205 else 185
        val f1Max = if (isHighRegister) 1080 else if (isMidRegister) 1000 else 960
        val f3MinBase = if (isHighRegister) 2000 else 1800
        val f3Max = if (isHighRegister) 4350 else 3850

        val f0Guard = if (syllableMeanF0.isFinite() && syllableMeanF0 > 90f) {
            safeRoundToInt(syllableMeanF0 * 0.88f, 160).coerceAtMost(245)
        } else {
            160
        }
        val cleanPoles = peaks.filter { it.freqHz >= f0Guard && it.bandwidthHz <= 720.0 }
            .ifEmpty { peaks }

        val tuples = ArrayList<AnchorTupleCand>(12)
        val m = cleanPoles.size
        for (i in 0 until m) {
            val f1Cand = cleanPoles[i]
            val f1 = f1Cand.freqHz
            if (f1 !in f1Min..f1Max) continue
            // Physical vowel-triangle F2 ceiling: open vowels (high F1) cannot jump to F3 (~2800 Hz)!
            val f2MaxPhys = ((if (isHighRegister) 3080 else 2800) - ((f1 - 300).coerceAtLeast(0) * 1.20).toInt())
                .coerceIn(1800, if (isHighRegister) 3050 else 2750)
            val f2Min = maxOf(540, f1 + 135)

            val f2Indices = (i + 1 until m).filter { j -> cleanPoles[j].freqHz in f2Min..f2MaxPhys }
            if (f2Indices.isEmpty()) {
                val f2Sh = findShoulderFreq(getEnvPowerDb(), minFreq, freqStep, numBins, maxOf(560, f1 + 160), f2MaxPhys)
                val f3Best = (i + 1 until m)
                    .map { cleanPoles[it] }
                    .filter { it.freqHz in maxOf(f3MinBase, f2Sh + 280)..f3Max }
                    .minByOrNull { p ->
                        val db3 = PhoneticScaleUtils.hzToBark(p.freqHz.toFloat()) - rb3
                        0.25 * db3 * db3 + 0.002 * p.bandwidthHz
                    }?.freqHz ?: maxOf(f2Sh + 500, refF3.roundToInt())
                val b1 = PhoneticScaleUtils.hzToBark(f1.toFloat()).toDouble()
                val b2 = PhoneticScaleUtils.hzToBark(f2Sh.toFloat()).toDouble()
                val b3 = PhoneticScaleUtils.hzToBark(f3Best.toFloat()).toDouble()
                var skipLow = 0.0
                for (s in 0 until i) {
                    if (cleanPoles[s].freqHz >= maxOf(215, f0Guard + 15) && cleanPoles[s].bandwidthHz < 650.0) {
                        skipLow += if (cleanPoles[s].bandwidthHz < 380.0) 2.5 else 1.5
                    }
                }
                val emit = -(0.20 * (b1 - rb1).pow(2) + 0.16 * (b2 - rb2).pow(2) + 0.20 * (b3 - rb3).pow(2) +
                    0.003 * f1Cand.bandwidthHz + 5.0 + skipLow)
                tuples.add(AnchorTupleCand(f1 = f1, f2 = f2Sh, f3 = f3Best, emitScore = emit))
                continue
            }

            for (j in f2Indices) {
                val f2Cand = cleanPoles[j]
                val f2 = f2Cand.freqHz
                val f3Cands = (j + 1 until m)
                    .map { cleanPoles[it] }
                    .filter { it.freqHz in maxOf(f3MinBase, f2 + 280)..f3Max }
                    .sortedBy { p ->
                        val db3 = PhoneticScaleUtils.hzToBark(p.freqHz.toFloat()) - rb3
                        0.30 * db3 * db3 + 0.0025 * p.bandwidthHz
                    }
                    .take(2)
                    .ifEmpty { listOf(FormantPeakCand(maxOf(f2 + 500, refF3.roundToInt()), 320.0, 0.0, 1.0)) }

                var skipCost = 0.0
                for (s in i + 1 until j) {
                    if (cleanPoles[s].bandwidthHz < 350.0) skipCost += 3.2
                    else if (cleanPoles[s].bandwidthHz < 600.0) skipCost += 1.6
                }
                for (s in 0 until i) {
                    if (cleanPoles[s].freqHz >= maxOf(215, f0Guard + 15)) {
                        if (cleanPoles[s].bandwidthHz < 380.0) skipCost += 3.2
                        else if (cleanPoles[s].bandwidthHz < 650.0) skipCost += 2.0
                    }
                }

                for (f3Cand in f3Cands) {
                    val f3 = f3Cand.freqHz
                    val b1 = PhoneticScaleUtils.hzToBark(f1.toFloat()).toDouble()
                    val b2 = PhoneticScaleUtils.hzToBark(f2.toFloat()).toDouble()
                    val b3 = PhoneticScaleUtils.hzToBark(f3.toFloat()).toDouble()
                    val refCost = 0.20 * (b1 - rb1).pow(2) + 0.16 * (b2 - rb2).pow(2) + 0.22 * (b3 - rb3).pow(2)
                    val bwCost = 0.0028 * f1Cand.bandwidthHz + 0.0028 * f2Cand.bandwidthHz + 0.0018 * f3Cand.bandwidthHz
                    val emit = -(refCost + bwCost + skipCost)
                    tuples.add(AnchorTupleCand(f1 = f1, f2 = f2, f3 = f3, emitScore = emit))
                }
            }
        }

        if (tuples.isEmpty()) {
            return listOf(AnchorTupleCand(refF1.roundToInt(), refF2.roundToInt(), refF3.roundToInt(), -12.0))
        }
        return tuples.sortedByDescending { it.emitScore }.take(10)
    }

    private fun solveViterbiFormantTrack(candLists: List<List<AnchorTupleCand>>): List<AnchorTupleCand> {
        val T = candLists.size
        if (T == 1) return listOf(candLists[0].first())

        val dp = Array(T) { t -> DoubleArray(candLists[t].size) { -1e12 } }
        val backPtr = Array(T) { t -> IntArray(candLists[t].size) { 0 } }

        for (j in candLists[0].indices) {
            dp[0][j] = candLists[0][j].emitScore
        }

        for (t in 1 until T) {
            val currList = candLists[t]
            val prevList = candLists[t - 1]
            for (j in currList.indices) {
                val curr = currList[j]
                val b1Curr = PhoneticScaleUtils.hzToBark(curr.f1.toFloat())
                val b2Curr = PhoneticScaleUtils.hzToBark(curr.f2.toFloat())
                val b3Curr = PhoneticScaleUtils.hzToBark(curr.f3.toFloat())

                var bestPrevScore = -1e12
                var bestPrevIdx = 0
                for (i in prevList.indices) {
                    val prev = prevList[i]
                    val db1 = abs(b1Curr - PhoneticScaleUtils.hzToBark(prev.f1.toFloat()))
                    val db2 = abs(b2Curr - PhoneticScaleUtils.hzToBark(prev.f2.toFloat()))
                    val db3 = abs(b3Curr - PhoneticScaleUtils.hzToBark(prev.f3.toFloat()))
                    // Calibrated Bark continuity cost: suppresses pole-hopping without freezing rapid [a->u]/[a->i] glides
                    val jumpCost = 0.45 * db1 * db1 + 0.38 * db2 * db2 + 0.18 * db3 * db3 + 0.15 * (db1 + db2)
                    val total = dp[t - 1][i] + curr.emitScore - jumpCost
                    if (total > bestPrevScore) {
                        bestPrevScore = total
                        bestPrevIdx = i
                    }
                }
                dp[t][j] = bestPrevScore
                backPtr[t][j] = bestPrevIdx
            }
        }

        val result = ArrayList<AnchorTupleCand>(T)
        var bestLastIdx = 0
        var bestLastVal = -1e12
        for (j in candLists[T - 1].indices) {
            if (dp[T - 1][j] > bestLastVal) {
                bestLastVal = dp[T - 1][j]
                bestLastIdx = j
            }
        }

        var currIdx = bestLastIdx
        for (t in T - 1 downTo 0) {
            result.add(candLists[t][currIdx])
            currIdx = backPtr[t][currIdx]
        }
        result.reverse()
        return result
    }

    private fun extractSpectralPeaks(
        envPowerDb: DoubleArray,
        minFreq: Int,
        freqStep: Int,
        numBins: Int
    ): List<FormantPeakCand> {
        val peaks = ArrayList<FormantPeakCand>()
        for (b in 1 until numBins - 1) {
            if (envPowerDb[b] > envPowerDb[b - 1] && envPowerDb[b] > envPowerDb[b + 1]) {
                val y1 = envPowerDb[b - 1]
                val y2 = envPowerDb[b]
                val y3 = envPowerDb[b + 1]
                val denom = 2.0 * (2.0 * y2 - y1 - y3)
                val rawDelta = if (denom.isFinite() && abs(denom) > 1e-6) (y1 - y3) / denom else 0.0
                val delta = if (rawDelta.isFinite()) rawDelta.coerceIn(-0.5, 0.5) else 0.0
                val exactFreq = safeRoundToInt(minFreq + (b + delta) * freqStep, minFreq + b * freqStep)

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
                peaks.add(FormantPeakCand(exactFreq, bw, y2, prominence))
            }
        }
        return peaks
    }

    private fun findShoulderFreq(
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

    private fun pointToSegmentDistanceBark(
        px: Float, py: Float,
        x1: Float, y1: Float,
        x2: Float, y2: Float
    ): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        val lenSq = dx * dx + dy * dy
        if (lenSq <= 1e-6f) return hypot(px - x1, py - y1)
        val t = (((px - x1) * dx + (py - y1) * dy) / lenSq).coerceIn(0f, 1f)
        val projX = x1 + t * dx
        val projY = y1 + t * dy
        return hypot(px - projX, py - projY)
    }

    private fun normalizedCorrAt(
        corrNum: DoubleArray,
        cumSq: DoubleArray,
        denL: Double,
        acfWin: Int,
        lag: Int
    ): Double {
        val denR = (cumSq[lag + acfWin] - cumSq[lag]).coerceAtLeast(0.0)
        val denom = sqrt(denL * denR)
        return if (denom > 1e-7) corrNum[lag] / denom else 0.0
    }

    /**
     * In-place Radix-2 Cooley-Tukey FFT / IFFT (n must be a power of 2).
     */
    private fun fftRadix2(re: DoubleArray, im: DoubleArray, n: Int, inverse: Boolean = false) {
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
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
            val ang = sign * 2.0 * Math.PI / len
            val wlenRe = cos(ang)
            val wlenIm = sin(ang)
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
                    val nextWRe = wRe * wlenRe - wIm * wlenIm
                    wIm = wRe * wlenIm + wIm * wlenRe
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

    private fun readMonoPcmFromWav(file: File): FloatArray? {
        return WavPcmDecoder.decodeMonoFloat(file)?.samples
    }
}
