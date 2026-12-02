package com.example.audio

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.Locale

/**
 * Desktop JVM (Windows / macOS / Linux) platform bridge for native `tg_jni`
 * (`TGrid-VAD 1.0` + `TGrid-AcouSeg 2.0`).
 *
 * Exposes the exact same public API as Android's `AcousticAlignPlatformBridge`.
 * Resolves the native library in order:
 * 1. Bundled classpath resource `/native/<os-arch>/<lib>` extracted to a temp file;
 * 2. Local development Cargo release output `native/tg-jni/target/release/<lib>`;
 * 3. Standard `System.loadLibrary("tg_jni")`.
 *
 * Gracefully degrades with `isAvailable() == false` when no compatible library is present.
 */
object AcousticAlignPlatformBridge {

    private val nativeCaps: AcousticAlignJsonCodec.NativeCapabilities by lazy {
        loadDesktopNativeLibrary()
    }

    private val nativeLoaded: Boolean
        get() = nativeCaps.loaded

    private fun loadDesktopNativeLibrary(): AcousticAlignJsonCodec.NativeCapabilities {
        val (platformDir, libFileName) = resolvePlatformLibrarySpec()

        // 1. Classpath resource `/native/<os-arch>/<lib>`
        val resourcePath = "/native/$platformDir/$libFileName"
        try {
            val stream = AcousticAlignPlatformBridge::class.java.getResourceAsStream(resourcePath)
                ?: Thread.currentThread().contextClassLoader?.getResourceAsStream(resourcePath.removePrefix("/"))
            if (stream != null) {
                stream.use { input ->
                    val tempDir = Files.createTempDirectory("phonacq-tg-jni-").toFile()
                    tempDir.deleteOnExit()
                    val tempLib = File(tempDir, libFileName)
                    tempLib.deleteOnExit()
                    FileOutputStream(tempLib).use { out ->
                        input.copyTo(out, bufferSize = 65_536)
                    }
                    System.load(tempLib.absolutePath)
                    val caps = probeJniCapabilities()
                    if (caps.loaded) return caps
                }
            }
        } catch (_: Throwable) {
            // Fall through to development path / system path
        }

        // 2. Development workspace target/release fallback
        val userDir = File(System.getProperty("user.dir") ?: ".")
        val devCandidates = listOf(
            File(userDir, "native/tg-jni/target/release/$libFileName"),
            File(userDir, "../native/tg-jni/target/release/$libFileName"),
            File(userDir, "desktop-windows/src/main/resources/native/$platformDir/$libFileName"),
            File(userDir, "src/main/resources/native/$platformDir/$libFileName")
        )
        for (candidate in devCandidates) {
            if (!candidate.isFile) continue
            try {
                System.load(candidate.canonicalPath)
                val caps = probeJniCapabilities()
                if (caps.loaded) return caps
            } catch (_: Throwable) {
                // Try next candidate
            }
        }

        // 3. System library path fallback
        return try {
            System.loadLibrary("tg_jni")
            probeJniCapabilities()
        } catch (_: Throwable) {
            AcousticAlignJsonCodec.NativeCapabilities(false, false, false, "")
        }
    }

    private fun probeJniCapabilities(): AcousticAlignJsonCodec.NativeCapabilities {
        return try {
            AcousticAlignJsonCodec.decodeVersionCapabilities(TgAcousticJni.nativeVersionJson())
        } catch (_: Throwable) {
            AcousticAlignJsonCodec.NativeCapabilities(false, false, false, "")
        }
    }

    private fun resolvePlatformLibrarySpec(): Pair<String, String> {
        val osName = System.getProperty("os.name", "").lowercase(Locale.ROOT)
        val osArch = System.getProperty("os.arch", "").lowercase(Locale.ROOT)
        val isArm64 = osArch.contains("aarch64") || osArch.contains("arm64")
        return when {
            osName.contains("win") -> {
                (if (isArm64) "win-arm64" else "win-x64") to "tg_jni.dll"
            }
            osName.contains("mac") || osName.contains("darwin") -> {
                (if (isArm64) "macos-arm64" else "macos-x64") to "libtg_jni.dylib"
            }
            else -> {
                (if (isArm64) "linux-arm64" else "linux-x64") to "libtg_jni.so"
            }
        }
    }

    fun isAvailable(): Boolean = nativeLoaded

    fun hasSwiftF0(): Boolean = nativeCaps.loaded && nativeCaps.hasSwiftF0

    fun hasDenoiser(): Boolean = nativeCaps.loaded && nativeCaps.hasDenoiser

    fun getModelsInfoJson(): String? {
        if (!nativeLoaded) return null
        return try {
            TgAcousticJni.nativeModelsInfoJson().takeIf { it.contains("\"ok\":true") }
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
        maxSnapSec: Double = 0.08
    ): NeuralSnapResult? {
        if (!nativeLoaded || samples.isEmpty() || sampleRate < 4000) return null
        if (!targetTimeSec.isFinite() || !minTimeSec.isFinite() || !maxTimeSec.isFinite() || maxTimeSec <= minTimeSec) {
            return null
        }
        return try {
            val req = AcousticAlignJsonCodec.encodeSnapRequest(
                targetTimeSec = targetTimeSec,
                minTimeSec = minTimeSec,
                maxTimeSec = maxTimeSec,
                maxSnapSec = maxSnapSec
            )
            val resp = TgAcousticJni.nativeSnapBoundarySegV2FromPcmJson(samples, sampleRate, req)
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

    fun destroyDenoiseStream48k(handle: Long) {
        if (handle <= 0L || !hasDenoiser()) return
        try {
            TgAcousticJni.nativeDenoiseStreamDestroy48k(handle)
        } catch (_: Throwable) {
            // Safe ignore on teardown
        }
    }
}
