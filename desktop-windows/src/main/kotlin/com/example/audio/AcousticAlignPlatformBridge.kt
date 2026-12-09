package com.example.audio

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale

/**
 * Desktop JVM (Windows / macOS / Linux) platform bridge for native `tg_jni`
 * (`TGrid-VAD 1.0` + `TGrid-AcouSeg 2.0`).
 *
 * Exposes the exact same public API as Android's `AcousticAlignPlatformBridge`.
 * Resolves the native library in order:
 * 1. Bundled classpath resource `/native/<os-arch>/<lib>` cached deterministically by SHA-256;
 * 2. Local development Cargo release output `native/tg-jni/target/<triple>/release/<lib>` and `target/release/<lib>`;
 * 3. Standard `System.loadLibrary("tg_jni")`.
 *
 * Gracefully degrades with `isAvailable() == false` when no compatible library is present.
 */
object AcousticAlignPlatformBridge {

    private data class PlatformLibrarySpec(
        val platformDir: String,
        val libFileName: String,
        val rustTargetTriple: String
    )

    private val nativeCaps: AcousticAlignJsonCodec.NativeCapabilities by lazy {
        loadDesktopNativeLibrary()
    }

    private val nativeLoaded: Boolean
        get() = nativeCaps.loaded

    private fun loadDesktopNativeLibrary(): AcousticAlignJsonCodec.NativeCapabilities {
        val spec = resolvePlatformLibrarySpec()
        val platformDir = spec.platformDir
        val libFileName = spec.libFileName

        // 1. Classpath resource `/native/<os-arch>/<lib>` extracted to a deterministic SHA-256 cache
        val resourcePath = "/native/$platformDir/$libFileName"
        try {
            val stream = AcousticAlignPlatformBridge::class.java.getResourceAsStream(resourcePath)
                ?: Thread.currentThread().contextClassLoader?.getResourceAsStream(resourcePath.removePrefix("/"))
            if (stream != null) {
                val libBytes = stream.use { it.readBytes() }
                if (libBytes.isNotEmpty()) {
                    val cachedLib = materializeCachedNativeLibrary(platformDir, libFileName, libBytes)
                    System.load(cachedLib.canonicalPath)
                    val caps = probeJniCapabilities()
                    if (caps.loaded) return caps
                }
            }
        } catch (_: Throwable) {
            // Fall through to development path / system path
        }

        // 2. Development workspace target/<triple>/release & target/release fallback
        val userDir = File(System.getProperty("user.dir") ?: ".")
        val triple = spec.rustTargetTriple
        val devCandidates = listOf(
            File(userDir, "native/tg-jni/target/$triple/release/$libFileName"),
            File(userDir, "../native/tg-jni/target/$triple/release/$libFileName"),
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

    private fun materializeCachedNativeLibrary(
        platformDir: String,
        libFileName: String,
        libBytes: ByteArray
    ): File {
        val fullHashHex = sha256Hex(libBytes)
        val hashPrefix = fullHashHex.substring(0, 16)
        val targetDir = File(resolveNativeCacheBaseDir(), "$platformDir/$hashPrefix")
        val targetFile = File(targetDir, libFileName)

        if (isMatchingCachedFile(targetFile, libBytes.size.toLong(), fullHashHex)) {
            return targetFile
        }

        Files.createDirectories(targetDir.toPath())
        val tmpPath = Files.createTempFile(targetDir.toPath(), "$libFileName.", ".tmp")
        try {
            Files.write(tmpPath, libBytes)
            val targetPath = targetFile.toPath()
            try {
                Files.move(tmpPath, targetPath, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            } catch (moveErr: Throwable) {
                // On Windows, a concurrent instance may have already moved & loaded targetFile.
                if (!isMatchingCachedFile(targetFile, libBytes.size.toLong(), fullHashHex)) {
                    try {
                        Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: Throwable) {
                        if (!isMatchingCachedFile(targetFile, libBytes.size.toLong(), fullHashHex)) {
                            throw moveErr
                        }
                    }
                }
            }
        } finally {
            runCatching { Files.deleteIfExists(tmpPath) }
        }
        return targetFile
    }

    private fun isMatchingCachedFile(file: File, expectedLength: Long, expectedSha256Hex: String): Boolean {
        if (!file.isFile || file.length() != expectedLength) return false
        return runCatching {
            sha256Hex(Files.readAllBytes(file.toPath())) == expectedSha256Hex
        }.getOrDefault(false)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hexChars = "0123456789abcdef"
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    private fun resolveNativeCacheBaseDir(): File {
        val osName = System.getProperty("os.name", "").lowercase(Locale.ROOT)
        val userHome = System.getProperty("user.home")
        return when {
            osName.contains("win") -> {
                val localAppData = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
                when {
                    localAppData != null -> File(localAppData, "PhonAcq/native")
                    !userHome.isNullOrBlank() -> File(userHome, "AppData/Local/PhonAcq/native")
                    else -> File(System.getProperty("java.io.tmpdir", "."), "PhonAcq/native")
                }
            }
            osName.contains("mac") || osName.contains("darwin") -> {
                if (!userHome.isNullOrBlank()) {
                    File(userHome, "Library/Caches/PhonAcq/native")
                } else {
                    File(System.getProperty("java.io.tmpdir", "."), "PhonAcq/native")
                }
            }
            else -> {
                val xdgCache = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }
                when {
                    xdgCache != null -> File(xdgCache, "PhonAcq/native")
                    !userHome.isNullOrBlank() -> File(userHome, ".cache/PhonAcq/native")
                    else -> File(System.getProperty("java.io.tmpdir", "."), "PhonAcq/native")
                }
            }
        }
    }

    private fun probeJniCapabilities(): AcousticAlignJsonCodec.NativeCapabilities {
        return try {
            val ver = TgAcousticJni.nativeVersionJson()
                ?: return AcousticAlignJsonCodec.NativeCapabilities(false, false, false, "")
            AcousticAlignJsonCodec.decodeVersionCapabilities(ver)
        } catch (_: Throwable) {
            AcousticAlignJsonCodec.NativeCapabilities(false, false, false, "")
        }
    }

    private fun resolvePlatformLibrarySpec(): PlatformLibrarySpec {
        val osName = System.getProperty("os.name", "").lowercase(Locale.ROOT)
        val osArch = System.getProperty("os.arch", "").lowercase(Locale.ROOT)
        val isArm64 = osArch.contains("aarch64") || osArch.contains("arm64")
        return when {
            osName.contains("win") -> {
                if (isArm64) {
                    PlatformLibrarySpec("win-arm64", "tg_jni.dll", "aarch64-pc-windows-msvc")
                } else {
                    PlatformLibrarySpec("win-x64", "tg_jni.dll", "x86_64-pc-windows-msvc")
                }
            }
            osName.contains("mac") || osName.contains("darwin") -> {
                if (isArm64) {
                    PlatformLibrarySpec("macos-arm64", "libtg_jni.dylib", "aarch64-apple-darwin")
                } else {
                    PlatformLibrarySpec("macos-x64", "libtg_jni.dylib", "x86_64-apple-darwin")
                }
            }
            else -> {
                if (isArm64) {
                    PlatformLibrarySpec("linux-arm64", "libtg_jni.so", "aarch64-unknown-linux-gnu")
                } else {
                    PlatformLibrarySpec("linux-x64", "libtg_jni.so", "x86_64-unknown-linux-gnu")
                }
            }
        }
    }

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
