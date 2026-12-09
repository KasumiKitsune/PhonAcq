package com.example.audio

import java.io.File

/**
 * Android platform bridge for native `tg_jni` (`TGrid-VAD 1.0` + `TGrid-AcouSeg 2.0`).
 *
 * Lazily loads `libtg_jni.so` via `System.loadLibrary("tg_jni")` and catches all [Throwable]s
 * so devices or unit-test JVMs without the native library gracefully fall back to classic DSP.
 */
object AcousticAlignPlatformBridge {

    private val nativeCaps: AcousticAlignJsonCodec.NativeCapabilities by lazy {
        try {
            System.loadLibrary("tg_jni")
            val ver = TgAcousticJni.nativeVersionJson()
                ?: return@lazy AcousticAlignJsonCodec.NativeCapabilities(false, false, false, "")
            AcousticAlignJsonCodec.decodeVersionCapabilities(ver)
        } catch (_: Throwable) {
            AcousticAlignJsonCodec.NativeCapabilities(false, false, false, "")
        }
    }

    private val nativeLoaded: Boolean
        get() = nativeCaps.loaded

    fun isAvailable(): Boolean = nativeLoaded

    fun hasSwiftF0(): Boolean = nativeCaps.loaded && nativeCaps.hasSwiftF0

    fun hasDenoiser(): Boolean = nativeCaps.loaded && nativeCaps.hasDenoiser

    fun getModelsInfoJson(): String? {
        if (!nativeLoaded) return null
        return try {
            TgAcousticJni.nativeModelsInfoJson()?.takeIf { it.contains("\"ok\":true") }
        } catch (_: Throwable) {
            null
        }
    }

    fun detectSpeechVadV2(
        wavFile: File,
        minSpeechSec: Double? = null,
        minSilenceSec: Double? = null
    ): NeuralVadResult? {
        if (!nativeLoaded || !wavFile.isFile || wavFile.length() <= 44L) return null
        return try {
            val opts = AcousticAlignJsonCodec.encodeVadOptions(minSpeechSec, minSilenceSec)
            val resp = TgAcousticJni.nativeDetectSpeechVadV2FromWavJson(wavFile.absolutePath, opts)
                ?: return null
            AcousticAlignJsonCodec.decodeVadResult(resp)
        } catch (_: Throwable) {
            null
        }
    }

    fun detectSpeechVadV2(
        samples: FloatArray,
        sampleRate: Int,
        minSpeechSec: Double? = null,
        minSilenceSec: Double? = null
    ): NeuralVadResult? {
        if (!nativeLoaded || samples.isEmpty() || sampleRate < 4000) return null
        return try {
            val opts = AcousticAlignJsonCodec.encodeVadOptions(minSpeechSec, minSilenceSec)
            val resp = TgAcousticJni.nativeDetectSpeechVadV2FromPcmJson(samples, sampleRate, opts)
                ?: return null
            AcousticAlignJsonCodec.decodeVadResult(resp)
        } catch (_: Throwable) {
            null
        }
    }

    fun alignSplitSegV2(
        wavFile: File,
        startSec: Double,
        endSec: Double,
        unitCount: Int,
        durationWeights: List<Double>? = null,
        acousticClasses: List<String>? = null,
        granularity: String = "syllable",
        includeAcousticProfile: Boolean = false
    ): NeuralAlignResult? {
        if (!nativeLoaded || !wavFile.isFile || wavFile.length() <= 44L) return null
        if (!startSec.isFinite() || !endSec.isFinite() || endSec <= startSec || unitCount <= 0) return null
        return try {
            val req = AcousticAlignJsonCodec.encodeAlignRequest(
                startSec = startSec,
                endSec = endSec,
                unitCount = unitCount,
                durationWeights = durationWeights,
                acousticClasses = acousticClasses,
                granularity = granularity,
                includeAcousticProfile = includeAcousticProfile
            )
            val resp = TgAcousticJni.nativeAlignSplitSegV2FromWavJson(wavFile.absolutePath, req)
                ?: return null
            AcousticAlignJsonCodec.decodeAlignResult(resp)
        } catch (_: Throwable) {
            null
        }
    }

    fun alignSplitSegV2(
        samples: FloatArray,
        sampleRate: Int,
        startSec: Double,
        endSec: Double,
        unitCount: Int,
        durationWeights: List<Double>? = null,
        acousticClasses: List<String>? = null,
        granularity: String = "syllable",
        includeAcousticProfile: Boolean = false,
        samplesOriginSec: Double = 0.0
    ): NeuralAlignResult? {
        if (!nativeLoaded || samples.isEmpty() || sampleRate < 4000) return null
        if (!startSec.isFinite() || !endSec.isFinite() || endSec <= startSec || unitCount <= 0) return null
        return try {
            val req = AcousticAlignJsonCodec.encodeAlignRequest(
                startSec = startSec,
                endSec = endSec,
                unitCount = unitCount,
                durationWeights = durationWeights,
                acousticClasses = acousticClasses,
                granularity = granularity,
                includeAcousticProfile = includeAcousticProfile,
                samplesOriginSec = samplesOriginSec
            )
            val resp = TgAcousticJni.nativeAlignSplitSegV2FromPcmJson(samples, sampleRate, req)
                ?: return null
            AcousticAlignJsonCodec.decodeAlignResult(resp)
        } catch (_: Throwable) {
            null
        }
    }

    fun extractAcousticProfileSegV2(
        samples: FloatArray,
        sampleRate: Int,
        samplesOriginSec: Double = 0.0,
        startSec: Double,
        endSec: Double
    ): SegAcousticProfile? {
        if (!nativeLoaded || samples.isEmpty() || sampleRate < 4000) return null
        if (!samplesOriginSec.isFinite() || !startSec.isFinite() || !endSec.isFinite() || endSec <= startSec) {
            return null
        }
        return try {
            val bytes = TgAcousticJni.nativeExtractAcousticProfileSegV2FromPcm(
                samples = samples,
                sampleRate = sampleRate,
                samplesOriginSec = samplesOriginSec,
                startSec = startSec,
                endSec = endSec
            ) ?: return null
            SegAcousticProfile.decodeTgap(bytes)?.takeIf { it.numFrames > 0 }
        } catch (_: Throwable) {
            null
        }
    }

    fun extractAcousticProfileSegV2(
        wavFile: File,
        startSec: Double,
        endSec: Double
    ): SegAcousticProfile? {
        if (!nativeLoaded || !wavFile.isFile || wavFile.length() <= 44L) return null
        if (!startSec.isFinite() || !endSec.isFinite() || endSec <= startSec) return null
        return try {
            val bytes = TgAcousticJni.nativeExtractAcousticProfileSegV2FromWav(
                wavPath = wavFile.absolutePath,
                startSec = startSec,
                endSec = endSec
            ) ?: return null
            SegAcousticProfile.decodeTgap(bytes)?.takeIf { it.numFrames > 0 }
        } catch (_: Throwable) {
            null
        }
    }

    fun extractVadPosteriorsV2(
        samples: FloatArray,
        sampleRate: Int,
        minSpeechSec: Double? = null,
        minSilenceSec: Double? = null
    ): NeuralVadPosteriors? {
        if (!nativeLoaded || samples.isEmpty() || sampleRate < 4000) return null
        return try {
            val opts = AcousticAlignJsonCodec.encodeVadOptions(minSpeechSec, minSilenceSec)
            val resp = TgAcousticJni.nativeExtractVadPosteriorsV2FromPcmJson(samples, sampleRate, opts)
                ?: return null
            AcousticAlignJsonCodec.decodeVadPosteriors(resp)
        } catch (_: Throwable) {
            null
        }
    }

    fun extractVadPosteriorsV2(
        wavFile: File,
        minSpeechSec: Double? = null,
        minSilenceSec: Double? = null
    ): NeuralVadPosteriors? {
        if (!nativeLoaded || !wavFile.isFile || wavFile.length() <= 44L) return null
        return try {
            val opts = AcousticAlignJsonCodec.encodeVadOptions(minSpeechSec, minSilenceSec)
            val resp = TgAcousticJni.nativeExtractVadPosteriorsV2FromWavJson(wavFile.absolutePath, opts)
                ?: return null
            AcousticAlignJsonCodec.decodeVadPosteriors(resp)
        } catch (_: Throwable) {
            null
        }
    }

    fun snapBoundarySegV2(
        samples: FloatArray,
        sampleRate: Int,
        targetTimeSec: Double,
        minTimeSec: Double,
        maxTimeSec: Double,
        maxSnapSec: Double = 0.08,
        samplesOriginSec: Double = 0.0
    ): NeuralSnapResult? {
        if (!nativeLoaded || samples.isEmpty() || sampleRate < 4000) return null
        if (
            !samplesOriginSec.isFinite() ||
            !targetTimeSec.isFinite() ||
            !minTimeSec.isFinite() ||
            !maxTimeSec.isFinite() ||
            maxTimeSec <= minTimeSec
        ) {
            return null
        }
        return try {
            val req = AcousticAlignJsonCodec.encodeSnapRequest(
                targetTimeSec = targetTimeSec,
                minTimeSec = minTimeSec,
                maxTimeSec = maxTimeSec,
                maxSnapSec = maxSnapSec,
                samplesOriginSec = samplesOriginSec
            )
            val resp = TgAcousticJni.nativeSnapBoundarySegV2FromPcmJson(samples, sampleRate, req)
                ?: return null
            AcousticAlignJsonCodec.decodeSnapResult(resp)
        } catch (_: Throwable) {
            null
        }
    }

    fun estimatePitchSwiftF0(
        samples: FloatArray,
        sampleRate: Int,
        startOffsetSec: Double = 0.0
    ): NeuralPitchTrack? {
        if (!hasSwiftF0() || samples.isEmpty() || sampleRate < 4000) return null
        return try {
            val flat = TgAcousticJni.nativeEstimatePitchSwiftF0FromPcm(samples, sampleRate)
            AcousticAlignJsonCodec.decodeSwiftF0Flat(
                flat = flat,
                startOffsetSec = startOffsetSec,
                modelTag = nativeCaps.swiftF0ModelTag
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun denoiseAuxPcm(samples: FloatArray, sampleRate: Int): FloatArray? {
        if (!hasDenoiser() || samples.isEmpty() || sampleRate < 4000) return null
        return try {
            TgAcousticJni.nativeDenoiseAuxPcm(samples, sampleRate)
                ?.takeIf { it.size == samples.size }
        } catch (_: Throwable) {
            null
        }
    }

    fun createDenoiseStream48k(): Long {
        if (!hasDenoiser()) return 0L
        return try {
            TgAcousticJni.nativeDenoiseStreamCreate48k().coerceAtLeast(0L)
        } catch (_: Throwable) {
            0L
        }
    }

    fun processDenoiseFrame48k(handle: Long, frame480: FloatArray): FloatArray? {
        if (!hasDenoiser() || handle <= 0L || frame480.size != 480) return null
        return try {
            TgAcousticJni.nativeDenoiseStreamProcess48k(handle, frame480)
                ?.takeIf { it.size == 480 }
        } catch (_: Throwable) {
            null
        }
    }

    fun processDenoiseFrame48kInto(
        handle: Long,
        inFrame480: FloatArray,
        outFrame480: FloatArray
    ): Boolean {
        if (!hasDenoiser() || handle <= 0L || inFrame480.size != 480 || outFrame480.size != 480) {
            return false
        }
        return try {
            TgAcousticJni.nativeDenoiseStreamProcess48kInto(handle, inFrame480, outFrame480)
        } catch (_: Throwable) {
            false
        }
    }

    fun destroyDenoiseStream48k(handle: Long) {
        if (handle <= 0L || !hasDenoiser()) return
        try {
            TgAcousticJni.nativeDenoiseStreamDestroy48k(handle)
        } catch (_: Throwable) {
            // Safe ignore on teardown
        }
    }
}
