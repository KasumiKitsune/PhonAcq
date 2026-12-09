package com.example.audio

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import kotlin.math.min

/**
 * Canonical RIFF/WAVE header parser and streaming mono PCM decoder shared across
 * acoustic analysis, spectrogram extraction, and speech quality evaluation.
 *
 * Pure Kotlin + standard `java.io` (compatible with Android `minSdk = 24` and Desktop JVM):
 * - Scans ALL RIFF/WAVE chunks cleanly (handles `data` before `fmt `, skips `JUNK`/`bext`/`LIST`/`INFO`/`fact`/`cue ` chunks,
 *   and respects RIFF word-alignment padding).
 * - Clamps `dataSize` to remaining file length and computes exact `durationSec = dataSize / byteRate` unaffected by trailing chunks.
 * - Supports format `1` (PCM 8/16/24/32-bit LE), format `3` (IEEE float 32/64-bit LE),
 *   and format `0xFFFE` (`WAVE_FORMAT_EXTENSIBLE` SubFormat GUIDs for PCM and IEEE float).
 * - Downmixes stereo/multi-channel audio to mono linearly and streams in 64 KB chunks without allocating full-file byte arrays.
 */
object WavPcmDecoder {

    const val FORMAT_PCM: Int = 1
    const val FORMAT_IEEE_FLOAT: Int = 3
    const val FORMAT_EXTENSIBLE: Int = 0xFFFE

    private const val STREAM_BUFFER_BYTES: Int = 65_536

    // KSDATAFORMAT_SUBTYPE_PCM:        {00000001-0000-0010-8000-00aa00389b71}
    private val GUID_SUBTYPE_PCM = byteArrayOf(
        0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10, 0x00,
        0x80.toByte(), 0x00, 0x00, 0xAA.toByte(), 0x00, 0x38, 0x9B.toByte(), 0x71
    )

    // KSDATAFORMAT_SUBTYPE_IEEE_FLOAT: {00000003-0000-0010-8000-00aa00389b71}
    private val GUID_SUBTYPE_IEEE_FLOAT = byteArrayOf(
        0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10, 0x00,
        0x80.toByte(), 0x00, 0x00, 0xAA.toByte(), 0x00, 0x38, 0x9B.toByte(), 0x71
    )

    data class WavHeaderInfo(
        val audioFormat: Int,
        val rawAudioFormat: Int,
        val channels: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        val validBitsPerSample: Int,
        val blockAlign: Int,
        val byteRate: Long,
        val dataOffset: Long,
        val dataSize: Long,
        val totalFrames: Long,
        val durationSec: Double
    ) {
        val bytesPerSample: Int get() = (bitsPerSample / 8).coerceAtLeast(1)

        val isSupportedPcmOrFloat: Boolean
            get() = when (audioFormat) {
                FORMAT_PCM -> bitsPerSample == 8 || bitsPerSample == 16 || bitsPerSample == 24 || bitsPerSample == 32
                FORMAT_IEEE_FLOAT -> bitsPerSample == 32 || bitsPerSample == 64
                else -> false
            }
    }

    data class DecodedMonoWav(
        val header: WavHeaderInfo,
        val samples: FloatArray
    )

    /**
     * Parses RIFF/WAVE metadata by scanning chunks until both `fmt ` and `data` chunks are located.
     * Returns `null` if the file is missing, truncated, not a valid RIFF/WAVE file, or missing `fmt `/`data`.
     */
    fun readHeader(file: File?): WavHeaderInfo? {
        if (file == null || !file.isFile) return null
        val fileLen = file.length()
        if (fileLen < 12L) return null

        return try {
            RandomAccessFile(file, "r").use { raf ->
                val riffHeader = ByteArray(12)
                if (readFullyUpTo(raf, riffHeader, 12) < 12) return null
                if (!matchesFourCc(riffHeader, 0, 'R', 'I', 'F', 'F') ||
                    !matchesFourCc(riffHeader, 8, 'W', 'A', 'V', 'E')
                ) {
                    return null
                }

                var foundFmt = false
                var foundData = false

                var rawAudioFormat = 0
                var resolvedAudioFormat = 0
                var channels = 0
                var sampleRate = 0
                var bitsPerSample = 0
                var validBitsPerSample = 0
                var headerBlockAlign = 0

                var dataOffset = 0L
                var rawDataSize = 0L

                val chunkHeader = ByteArray(8)
                val fmtBuf = ByteArray(40)

                while (raf.filePointer + 8L <= fileLen) {
                    if (readFullyUpTo(raf, chunkHeader, 8) < 8) break
                    val chunkSize = readUInt32LE(chunkHeader, 4)
                    val chunkStart = raf.filePointer
                    val remaining = (fileLen - chunkStart).coerceAtLeast(0L)

                    if (matchesFourCc(chunkHeader, 0, 'f', 'm', 't', ' ')) {
                        val availFmt = min(chunkSize, remaining)
                        if (availFmt >= 16L) {
                            val toRead = min(availFmt, 40L).toInt()
                            if (readFullyUpTo(raf, fmtBuf, toRead) >= 16) {
                                rawAudioFormat = readUInt16LE(fmtBuf, 0)
                                resolvedAudioFormat = rawAudioFormat
                                channels = readUInt16LE(fmtBuf, 2)
                                sampleRate = readInt32LE(fmtBuf, 4)
                                // bytes 8..11: header byteRate (recomputed from canonical sampleRate * blockAlign below)
                                headerBlockAlign = readUInt16LE(fmtBuf, 12)
                                bitsPerSample = readUInt16LE(fmtBuf, 14)
                                validBitsPerSample = bitsPerSample

                                if (rawAudioFormat == FORMAT_EXTENSIBLE && toRead >= 40) {
                                    val cbSize = readUInt16LE(fmtBuf, 16)
                                    if (cbSize >= 22) {
                                        val vb = readUInt16LE(fmtBuf, 18)
                                        if (vb in 1..bitsPerSample) {
                                            validBitsPerSample = vb
                                        }
                                        resolvedAudioFormat = resolveExtensibleSubFormat(fmtBuf, 24)
                                    }
                                }
                                foundFmt = true
                            }
                        }
                    } else if (matchesFourCc(chunkHeader, 0, 'd', 'a', 't', 'a')) {
                        dataOffset = chunkStart
                        rawDataSize = min(chunkSize, remaining)
                        foundData = true
                    }

                    if (foundFmt && foundData) break

                    // Advance to next chunk (with 1-byte RIFF word-alignment padding on odd chunk sizes)
                    val paddedSize = chunkSize + (chunkSize and 1L)
                    if (paddedSize < 0L || chunkStart > fileLen - paddedSize) break
                    val nextPos = chunkStart + paddedSize
                    if (nextPos <= chunkStart) break
                    raf.seek(nextPos)
                }

                if (!foundFmt || !foundData) return null
                if (channels !in 1..64 || sampleRate !in 4000..384000 || bitsPerSample !in 8..64) return null

                val bytesPerSample = (bitsPerSample + 7) / 8
                val canonicalBlockAlign = channels * bytesPerSample
                if (canonicalBlockAlign <= 0) return null

                // Prefer canonical blockAlign for standard byte-aligned formats so corrupted headers never misalign frames
                val effectiveBlockAlign = if (bitsPerSample % 8 == 0) {
                    canonicalBlockAlign
                } else if (headerBlockAlign >= canonicalBlockAlign) {
                    headerBlockAlign
                } else {
                    canonicalBlockAlign
                }

                val totalFrames = rawDataSize / effectiveBlockAlign.toLong()
                val clampedDataSize = totalFrames * effectiveBlockAlign.toLong()
                val byteRate = sampleRate.toLong() * effectiveBlockAlign.toLong()
                val durationSec = if (byteRate > 0L) {
                    clampedDataSize.toDouble() / byteRate.toDouble()
                } else {
                    0.0
                }

                WavHeaderInfo(
                    audioFormat = resolvedAudioFormat,
                    rawAudioFormat = rawAudioFormat,
                    channels = channels,
                    sampleRate = sampleRate,
                    bitsPerSample = bitsPerSample,
                    validBitsPerSample = validBitsPerSample,
                    blockAlign = effectiveBlockAlign,
                    byteRate = byteRate,
                    dataOffset = dataOffset,
                    dataSize = clampedDataSize,
                    totalFrames = totalFrames,
                    durationSec = durationSec
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Streams mono normalized `Float` samples in `[-1.0, 1.0]` from [file] in 64 KB byte chunks.
     * Never allocates a full-file `ByteArray` or `FloatArray`.
     * Returns the parsed [WavHeaderInfo] on success, or `null` if the file is unreadable/unsupported.
     */
    fun streamMonoFloat(
        file: File?,
        maxFrames: Long = Long.MAX_VALUE,
        onChunk: (samples: FloatArray, count: Int) -> Unit
    ): WavHeaderInfo? {
        if (file == null) return null
        val header = readHeader(file) ?: return null
        if (!header.isSupportedPcmOrFloat || header.totalFrames <= 0L) return null

        val framesToRead = min(header.totalFrames, maxFrames).coerceAtLeast(0L)
        if (framesToRead <= 0L) return header

        val blockAlign = header.blockAlign
        val framesPerChunk = (STREAM_BUFFER_BYTES / blockAlign).coerceAtLeast(1)
        val byteBuf = ByteArray(framesPerChunk * blockAlign)
        val floatBuf = FloatArray(framesPerChunk)

        return try {
            FileInputStream(file).use { fis ->
                fis.channel.position(header.dataOffset)
                BufferedInputStream(fis, STREAM_BUFFER_BYTES).use { bis ->
                    var remainingFrames = framesToRead
                    while (remainingFrames > 0L) {
                        val batchFrames = min(remainingFrames, framesPerChunk.toLong()).toInt()
                        val targetBytes = batchFrames * blockAlign
                        val bytesRead = readStreamBytes(bis, byteBuf, targetBytes)
                        val decodedFrames = bytesRead / blockAlign
                        if (decodedFrames <= 0) break

                        decodeBlockToMonoFloat(
                            src = byteBuf,
                            frameCount = decodedFrames,
                            audioFormat = header.audioFormat,
                            bitsPerSample = header.bitsPerSample,
                            channels = header.channels,
                            blockAlign = blockAlign,
                            dst = floatBuf,
                            dstOffset = 0
                        )
                        onChunk(floatBuf, decodedFrames)
                        remainingFrames -= decodedFrames.toLong()
                        if (bytesRead < targetBytes) break
                    }
                }
            }
            header
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Decodes [file] directly into a single preallocated mono `FloatArray` in `[-1.0, 1.0]`
     * using 64 KB chunked streaming I/O (zero full-file raw `ByteArray` residency).
     */
    fun decodeMonoFloat(
        file: File?,
        maxFrames: Int = Int.MAX_VALUE
    ): DecodedMonoWav? {
        if (file == null) return null
        val header = readHeader(file) ?: return null
        if (!header.isSupportedPcmOrFloat || header.totalFrames <= 0L) return null

        val targetFramesLong = min(header.totalFrames, maxFrames.toLong().coerceAtLeast(0L))
        if (targetFramesLong <= 0L || targetFramesLong > Int.MAX_VALUE.toLong()) return null
        val targetFrames = targetFramesLong.toInt()

        val blockAlign = header.blockAlign
        val framesPerChunk = (STREAM_BUFFER_BYTES / blockAlign).coerceAtLeast(1)
        val byteBuf = ByteArray(framesPerChunk * blockAlign)
        val pcm = FloatArray(targetFrames)

        return try {
            var written = 0
            FileInputStream(file).use { fis ->
                fis.channel.position(header.dataOffset)
                BufferedInputStream(fis, STREAM_BUFFER_BYTES).use { bis ->
                    while (written < targetFrames) {
                        val batchFrames = min(targetFrames - written, framesPerChunk)
                        val targetBytes = batchFrames * blockAlign
                        val bytesRead = readStreamBytes(bis, byteBuf, targetBytes)
                        val decodedFrames = bytesRead / blockAlign
                        if (decodedFrames <= 0) break

                        decodeBlockToMonoFloat(
                            src = byteBuf,
                            frameCount = decodedFrames,
                            audioFormat = header.audioFormat,
                            bitsPerSample = header.bitsPerSample,
                            channels = header.channels,
                            blockAlign = blockAlign,
                            dst = pcm,
                            dstOffset = written
                        )
                        written += decodedFrames
                        if (bytesRead < targetBytes) break
                    }
                }
            }
            if (written <= 0) return null
            val finalPcm = if (written == targetFrames) pcm else pcm.copyOf(written)
            DecodedMonoWav(header = header, samples = finalPcm)
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeBlockToMonoFloat(
        src: ByteArray,
        frameCount: Int,
        audioFormat: Int,
        bitsPerSample: Int,
        channels: Int,
        blockAlign: Int,
        dst: FloatArray,
        dstOffset: Int
    ) {
        val bytesPerSample = bitsPerSample / 8
        val invChannels = 1.0f / channels.toFloat()

        // Fast path for canonical 16-bit mono PCM (most common PhonAcq recording format)
        if (audioFormat == FORMAT_PCM && bitsPerSample == 16 && channels == 1 && blockAlign == 2) {
            var pos = 0
            for (f in 0 until frameCount) {
                val b0 = src[pos].toInt() and 0xFF
                val b1 = src[pos + 1].toInt()
                dst[dstOffset + f] = ((b1 shl 8) or b0).toFloat() / 32768f
                pos += 2
            }
            return
        }

        for (f in 0 until frameCount) {
            val frameBase = f * blockAlign
            if (channels == 1) {
                dst[dstOffset + f] = decodeSingleSample(src, frameBase, audioFormat, bitsPerSample)
            } else {
                var sum = 0f
                var chPos = frameBase
                for (c in 0 until channels) {
                    sum += decodeSingleSample(src, chPos, audioFormat, bitsPerSample)
                    chPos += bytesPerSample
                }
                dst[dstOffset + f] = sum * invChannels
            }
        }
    }

    private fun decodeSingleSample(
        src: ByteArray,
        offset: Int,
        audioFormat: Int,
        bitsPerSample: Int
    ): Float {
        return if (audioFormat == FORMAT_PCM) {
            when (bitsPerSample) {
                8 -> ((src[offset].toInt() and 0xFF) - 128) / 128f
                16 -> {
                    val b0 = src[offset].toInt() and 0xFF
                    val b1 = src[offset + 1].toInt()
                    ((b1 shl 8) or b0).toFloat() / 32768f
                }
                24 -> {
                    val b0 = src[offset].toInt() and 0xFF
                    val b1 = src[offset + 1].toInt() and 0xFF
                    val b2 = src[offset + 2].toInt()
                    val signed24 = ((b2 shl 24) or (b1 shl 16) or (b0 shl 8)) shr 8
                    signed24.toFloat() / 8388608f
                }
                32 -> {
                    val v = readInt32LE(src, offset)
                    (v.toDouble() / 2147483648.0).toFloat()
                }
                else -> 0f
            }
        } else if (audioFormat == FORMAT_IEEE_FLOAT) {
            when (bitsPerSample) {
                32 -> {
                    val f = Float.fromBits(readInt32LE(src, offset))
                    if (f.isFinite()) f.coerceIn(-1f, 1f) else 0f
                }
                64 -> {
                    val d = Double.fromBits(readInt64LE(src, offset))
                    if (d.isFinite()) d.toFloat().coerceIn(-1f, 1f) else 0f
                }
                else -> 0f
            }
        } else {
            0f
        }
    }

    private fun resolveExtensibleSubFormat(buf: ByteArray, guidOffset: Int): Int {
        if (matchesBytes(buf, guidOffset, GUID_SUBTYPE_PCM)) return FORMAT_PCM
        if (matchesBytes(buf, guidOffset, GUID_SUBTYPE_IEEE_FLOAT)) return FORMAT_IEEE_FLOAT
        // Standard KSDATAFORMAT base GUID tail check: bytes 4..15 match GUID_SUBTYPE_PCM[4..15]
        var baseMatches = true
        for (i in 4 until 16) {
            if (buf[guidOffset + i] != GUID_SUBTYPE_PCM[i]) {
                baseMatches = false
                break
            }
        }
        return if (baseMatches) readUInt16LE(buf, guidOffset) else FORMAT_EXTENSIBLE
    }

    private fun matchesBytes(buf: ByteArray, offset: Int, target: ByteArray): Boolean {
        for (i in target.indices) {
            if (buf[offset + i] != target[i]) return false
        }
        return true
    }

    private fun matchesFourCc(buf: ByteArray, offset: Int, c0: Char, c1: Char, c2: Char, c3: Char): Boolean {
        return buf[offset] == c0.code.toByte() &&
            buf[offset + 1] == c1.code.toByte() &&
            buf[offset + 2] == c2.code.toByte() &&
            buf[offset + 3] == c3.code.toByte()
    }

    private fun readUInt16LE(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readInt32LE(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun readUInt32LE(buf: ByteArray, offset: Int): Long {
        return readInt32LE(buf, offset).toLong() and 0xFFFFFFFFL
    }

    private fun readInt64LE(buf: ByteArray, offset: Int): Long {
        val lo = readUInt32LE(buf, offset)
        val hi = readUInt32LE(buf, offset + 4)
        return lo or (hi shl 32)
    }

    private fun readFullyUpTo(raf: RandomAccessFile, buf: ByteArray, count: Int): Int {
        var total = 0
        while (total < count) {
            val n = raf.read(buf, total, count - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun readStreamBytes(bis: BufferedInputStream, buf: ByteArray, count: Int): Int {
        var total = 0
        while (total < count) {
            val n = bis.read(buf, total, count - total)
            if (n <= 0) break
            total += n
        }
        return total
    }
}
