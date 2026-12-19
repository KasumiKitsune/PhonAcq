package com.example.utils

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Pure-Kotlin / Pure-JVM lossless PCM audio normalizer shared across Android and Desktop.
 *
 * Converts any standard uncompressed RIFF/WAVE (8/16/24/32-bit PCM, 32/64-bit IEEE Float,
 * extensible WAVE_FORMAT_EXTENSIBLE, mono or multi-channel, arbitrary chunk ordering) or
 * AIFF/AIFC uncompressed PCM into PhonAcq's canonical 44-byte RIFF 16-bit Mono PCM `.wav`
 * so `AcousticAnalyzer` (F0, Formants, Spectrogram) and `SpeechQualityEvaluator` work identically.
 */
object AudioWavNormalizer {

    internal const val MIN_INPUT_SAMPLE_RATE = 4000
    internal const val MAX_INPUT_SAMPLE_RATE = 384000
    private const val MIN_SAMPLE_RATE = 16000
    private const val MAX_SAMPLE_RATE = 48000
    private const val DEFAULT_TARGET_RATE = 44100
    private const val STREAM_CHUNK_FRAMES = 4096
    private const val STREAM_IO_BUFFER_BYTES = 65536
    private const val MAX_CHANNELS = 64
    private const val MAX_RESAMPLE_OUTPUT_SAMPLES = 32 * 1024 * 1024
    internal const val MAX_CANONICAL_WAV_DATA_BYTES = Int.MAX_VALUE.toLong() - 64L

    /**
     * Stateful chunked writer that streams mono float or 16-bit LE PCM chunks to a 64 KB
     * [BufferedOutputStream] (with optional stateful linear resampling when [initialSrcRate] is
     * outside `[16000..48000]`) and backfills the canonical 44-byte RIFF/WAVE header on [finish].
     */
    internal class StreamingMono16WavWriter(
        private val outputWavFile: File,
        initialSrcRate: Int
    ) : Closeable {

        init {
            require(initialSrcRate in MIN_INPUT_SAMPLE_RATE..MAX_INPUT_SAMPLE_RATE) {
                "Unsupported input sample rate: $initialSrcRate (expected $MIN_INPUT_SAMPLE_RATE..$MAX_INPUT_SAMPLE_RATE)"
            }
        }

        private val safeSrcRate = initialSrcRate
        val targetSampleRate: Int = if (safeSrcRate in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE) {
            safeSrcRate
        } else {
            DEFAULT_TARGET_RATE
        }
        val needsResample: Boolean = safeSrcRate != targetSampleRate
        private val ratio: Double = safeSrcRate.toDouble() / targetSampleRate.toDouble()

        private var nextOutIdx: Long = 0L
        private var totalInputFrames: Long = 0L
        private var prevSample: Float = 0f
        private var hasPrevSample: Boolean = false

        var totalDataBytes: Long = 0L
            private set

        private val pcmOutBuf = ByteArray(STREAM_CHUNK_FRAMES * 2)
        private var bos: BufferedOutputStream?
        private var closed = false
        private var finalized = false

        init {
            outputWavFile.parentFile?.mkdirs()
            val stream = BufferedOutputStream(FileOutputStream(outputWavFile), STREAM_IO_BUFFER_BYTES)
            stream.write(ByteArray(44)) // 44-byte placeholder RIFF/WAVE header
            bos = stream
        }

        fun canAcceptMore(): Boolean = !closed && !finalized && totalDataBytes + 2L <= MAX_CANONICAL_WAV_DATA_BYTES

        /**
         * Fast path for already-mono 16-bit LE PCM when no resampling is needed.
         */
        fun writeRawMono16Le(bytes: ByteArray, offset: Int, length: Int) {
            if (closed || finalized || length < 2) return
            if (needsResample) {
                throw IllegalStateException("Cannot write raw 16-bit PCM directly when resampling is active")
            }
            val outStream = bos ?: return
            val evenLen = length and 1.inv()
            val remainingCap = (MAX_CANONICAL_WAV_DATA_BYTES - totalDataBytes).coerceAtLeast(0L)
            val toWrite = min(evenLen.toLong(), remainingCap and 1L.inv()).toInt()
            if (toWrite <= 0) return
            outStream.write(bytes, offset, toWrite)
            totalDataBytes += toWrite.toLong()
            totalInputFrames += (toWrite / 2).toLong()
        }

        /**
         * Streams [count] mono float samples through optional stateful linear resampling and
         * writes 16-bit LE PCM bytes to the underlying buffered stream.
         */
        fun writeMonoFloats(samples: FloatArray, count: Int) {
            if (closed || finalized || count <= 0 || !canAcceptMore()) return
            val outStream = bos ?: return
            val safeCount = min(count, samples.size)
            if (safeCount <= 0) return

            var pcmOutPos = 0
            fun emitPcmSample(sample: Float) {
                if (totalDataBytes + 2L > MAX_CANONICAL_WAV_DATA_BYTES) return
                val safeS = if (sample.isFinite()) sample.coerceIn(-1f, 1f) else 0f
                val clamped = (safeS * 32767f).roundToInt().coerceIn(-32768, 32767)
                pcmOutBuf[pcmOutPos++] = (clamped and 0xFF).toByte()
                pcmOutBuf[pcmOutPos++] = ((clamped ushr 8) and 0xFF).toByte()
                totalDataBytes += 2L
                if (pcmOutPos >= pcmOutBuf.size) {
                    outStream.write(pcmOutBuf, 0, pcmOutPos)
                    pcmOutPos = 0
                }
            }

            if (!needsResample) {
                for (i in 0 until safeCount) {
                    if (totalDataBytes + 2L > MAX_CANONICAL_WAV_DATA_BYTES) break
                    emitPcmSample(samples[i])
                }
                if (pcmOutPos > 0) {
                    outStream.write(pcmOutBuf, 0, pcmOutPos)
                }
                totalInputFrames += safeCount.toLong()
                return
            }

            val chunkStart = totalInputFrames
            val chunkEnd = chunkStart + safeCount.toLong()
            while (totalDataBytes + 2L <= MAX_CANONICAL_WAV_DATA_BYTES) {
                val pos = nextOutIdx.toDouble() * ratio
                val i0 = pos.toLong()
                val i1 = i0 + 1L
                if (i1 >= chunkEnd) break

                val s0 = if (i0 < chunkStart && hasPrevSample) {
                    prevSample
                } else {
                    val idx0 = (i0 - chunkStart).toInt().coerceIn(0, safeCount - 1)
                    val raw0 = samples[idx0]
                    if (raw0.isFinite()) raw0.coerceIn(-1f, 1f) else 0f
                }
                val idx1 = (i1 - chunkStart).toInt().coerceIn(0, safeCount - 1)
                val raw1 = samples[idx1]
                val s1 = if (raw1.isFinite()) raw1.coerceIn(-1f, 1f) else 0f
                val frac = (pos - i0.toDouble()).toFloat()
                emitPcmSample(s0 * (1f - frac) + s1 * frac)
                nextOutIdx++
            }
            if (pcmOutPos > 0) {
                outStream.write(pcmOutBuf, 0, pcmOutPos)
            }
            val lastRaw = samples[safeCount - 1]
            prevSample = if (lastRaw.isFinite()) lastRaw.coerceIn(-1f, 1f) else 0f
            hasPrevSample = true
            totalInputFrames = chunkEnd
        }

        fun finish(): Boolean {
            if (finalized) return totalDataBytes > 0L
            finalized = true
            val outStream = bos ?: return false
            if (totalInputFrames <= 0L) {
                close()
                return false
            }

            if (needsResample) {
                val rawOutLen = totalInputFrames.toDouble() / ratio
                val expectedOutLen = max(
                    1L,
                    if (rawOutLen.isFinite()) rawOutLen.coerceIn(1.0, 1e9).roundToLong() else totalInputFrames
                )
                var pcmOutPos = 0
                val safeTail = if (prevSample.isFinite()) prevSample.coerceIn(-1f, 1f) else 0f
                val clamped = (safeTail * 32767f).roundToInt().coerceIn(-32768, 32767)
                val lo = (clamped and 0xFF).toByte()
                val hi = ((clamped ushr 8) and 0xFF).toByte()
                while (nextOutIdx < expectedOutLen && totalDataBytes + 2L <= MAX_CANONICAL_WAV_DATA_BYTES) {
                    pcmOutBuf[pcmOutPos++] = lo
                    pcmOutBuf[pcmOutPos++] = hi
                    totalDataBytes += 2L
                    if (pcmOutPos >= pcmOutBuf.size) {
                        outStream.write(pcmOutBuf, 0, pcmOutPos)
                        pcmOutPos = 0
                    }
                    nextOutIdx++
                }
                if (pcmOutPos > 0) {
                    outStream.write(pcmOutBuf, 0, pcmOutPos)
                }
            }

            outStream.flush()
            outStream.close()
            bos = null
            closed = true

            if (totalDataBytes <= 0L) return false

            RandomAccessFile(outputWavFile, "rw").use { raf ->
                raf.seek(0L)
                raf.write(buildCanonicalWavHeader(totalDataBytes.toInt(), targetSampleRate))
            }
            return outputWavFile.exists() && outputWavFile.length() == 44L + totalDataBytes
        }

        override fun close() {
            if (!closed) {
                closed = true
                runCatching { bos?.close() }
                bos = null
            }
        }
    }

    data class QuickWavHeaderInfo(
        val isCanonicalMono16Pcm: Boolean,
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val formatTag: Int,
        val durationMs: Long,
        val dataSize: Long = 0L
    )

    internal data class RiffWaveHeader(
        val formatTag: Int,
        val channels: Int,
        val sampleRate: Int,
        val byteRate: Int,
        val blockAlign: Int,
        val bitsPerSample: Int,
        val dataOffset: Long,
        val dataSize: Long,
        val fileLength: Long
    )

    private val WAVE_EXTENSIBLE_GUID_TAIL = byteArrayOf(
        0x00, 0x00, 0x10, 0x00,
        0x80.toByte(), 0x00, 0x00, 0xAA.toByte(),
        0x00, 0x38, 0x9B.toByte(), 0x71
    )

    internal fun resolveWaveFormatTag(rawTag: Int, fmtBytes: ByteArray): Int {
        if (rawTag != 0xFFFE) return rawTag
        if (fmtBytes.size >= 40) {
            val bb = ByteBuffer.wrap(fmtBytes).order(ByteOrder.LITTLE_ENDIAN)
            val subTag = bb.getShort(24).toInt() and 0xFFFF
            val subHigh = bb.getShort(26).toInt() and 0xFFFF
            var guidTailMatches = subHigh == 0
            if (guidTailMatches) {
                for (i in WAVE_EXTENSIBLE_GUID_TAIL.indices) {
                    if (fmtBytes[28 + i] != WAVE_EXTENSIBLE_GUID_TAIL[i]) {
                        guidTailMatches = false
                        break
                    }
                }
            }
            return if (guidTailMatches) subTag else 0xFFFE
        }
        if (fmtBytes.size >= 26) {
            return ByteBuffer.wrap(fmtBytes, 24, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        }
        return rawTag
    }

    /**
     * Single shared RIFF/WAVE chunk scanner supporting arbitrary chunk ordering (including `data`
     * before `fmt `), zero-length `JUNK`/`PAD ` chunks, `WAVE_FORMAT_EXTENSIBLE` SubFormat GUIDs,
     * and clamping `dataSize` to remaining file length to ignore trailing metadata chunks.
     */
    internal fun scanRiffWaveHeader(file: File): RiffWaveHeader? {
        if (!file.exists() || !file.isFile || file.length() < 44L) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                val header = ByteArray(12)
                if (raf.read(header) != 12) return null
                val riff = String(header, 0, 4, Charsets.US_ASCII)
                val wave = String(header, 8, 4, Charsets.US_ASCII)
                if (riff != "RIFF" || wave != "WAVE") return null

                var fmtFound = false
                var formatTag = 0
                var channels = 0
                var sampleRate = 0
                var byteRate = 0
                var blockAlign = 0
                var bitsPerSample = 0
                var dataOffset = -1L
                var dataSize = 0L

                val chunkHeader = ByteArray(8)
                while (raf.filePointer + 8L <= fileLen) {
                    if (raf.read(chunkHeader) != 8) break
                    val chunkId = String(chunkHeader, 0, 4, Charsets.US_ASCII)
                    val chunkSize = ByteBuffer.wrap(chunkHeader, 4, 4)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .int
                        .toLong() and 0xFFFFFFFFL

                    val chunkStart = raf.filePointer
                    if (chunkId == "fmt " && chunkSize >= 16L) {
                        val fmtBytes = ByteArray(min(chunkSize, 64L).toInt())
                        raf.readFully(fmtBytes)
                        val bb = ByteBuffer.wrap(fmtBytes).order(ByteOrder.LITTLE_ENDIAN)
                        val rawTag = bb.short.toInt() and 0xFFFF
                        channels = bb.short.toInt() and 0xFFFF
                        sampleRate = bb.int
                        byteRate = bb.int
                        blockAlign = bb.short.toInt() and 0xFFFF
                        bitsPerSample = bb.short.toInt() and 0xFFFF
                        formatTag = resolveWaveFormatTag(rawTag, fmtBytes)
                        fmtFound = true
                    } else if (chunkId == "data" && dataOffset < 0L) {
                        dataOffset = chunkStart
                        dataSize = min(chunkSize, fileLen - chunkStart).coerceAtLeast(0L)
                    }

                    if (fmtFound && dataOffset >= 0L) break

                    val padded = chunkSize + (chunkSize and 1L)
                    val nextPos = chunkStart + padded
                    if (nextPos < chunkStart || nextPos > fileLen) break
                    raf.seek(nextPos)
                }

                if (!fmtFound || dataOffset < 0L || dataSize <= 0L) return null
                RiffWaveHeader(
                    formatTag = formatTag,
                    channels = channels,
                    sampleRate = sampleRate,
                    byteRate = byteRate,
                    blockAlign = blockAlign,
                    bitsPerSample = bitsPerSample,
                    dataOffset = dataOffset,
                    dataSize = dataSize,
                    fileLength = fileLen
                )
            }
        }.getOrNull()
    }

    /**
     * Fast non-allocating header scan for `.wav` files to estimate duration and check whether
     * a direct byte copy is already canonical 16-bit mono PCM with a standard 44-byte header.
     */
    fun inspectWavHeader(file: File): QuickWavHeaderInfo? {
        val hdr = scanRiffWaveHeader(file) ?: return null
        val safeChannels = hdr.channels.coerceAtLeast(1)
        val safeSampleRate = hdr.sampleRate.coerceAtLeast(1)
        val effectiveByteRate = if (hdr.byteRate > 0) {
            hdr.byteRate.toLong()
        } else {
            safeSampleRate.toLong() * safeChannels * max(1, hdr.bitsPerSample / 8)
        }
        val durationMs = if (effectiveByteRate > 0L) {
            ((hdr.dataSize * 1000L) / effectiveByteRate).coerceAtLeast(1L)
        } else {
            0L
        }
        val isCanonical = hdr.formatTag == 1 &&
            hdr.channels == 1 &&
            hdr.bitsPerSample == 16 &&
            hdr.dataOffset == 44L &&
            hdr.dataSize > 0L &&
            (44L + hdr.dataSize) == hdr.fileLength &&
            hdr.sampleRate in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE

        return QuickWavHeaderInfo(
            isCanonicalMono16Pcm = isCanonical,
            sampleRate = safeSampleRate,
            channels = safeChannels,
            bitsPerSample = hdr.bitsPerSample,
            formatTag = hdr.formatTag,
            durationMs = durationMs,
            dataSize = hdr.dataSize
        )
    }

    /**
     * Attempts to decode RIFF/WAVE or AIFF/AIFC uncompressed PCM/Float audio directly in pure Kotlin
     * and write a canonical 44-byte 16-bit Mono PCM `.wav` to [outputWavFile].
     */
    fun tryNormalizeRiffOrAiffToMono16Wav(inputFile: File, outputWavFile: File): Boolean {
        if (!inputFile.exists() || !inputFile.isFile || inputFile.length() < 16L) return false

        // Fast path: already canonical 44-byte header 16-bit mono PCM WAV in [16kHz..48kHz]
        val wavInfo = inspectWavHeader(inputFile)
        if (wavInfo != null && wavInfo.isCanonicalMono16Pcm) {
            return runCatching {
                outputWavFile.parentFile?.mkdirs()
                if (inputFile.canonicalPath != outputWavFile.canonicalPath) {
                    inputFile.copyTo(outputWavFile, overwrite = true)
                }
                outputWavFile.exists() && outputWavFile.length() > 44L
            }.getOrDefault(false)
        }

        val magic = ByteArray(12)
        val readMagic = runCatching {
            FileInputStream(inputFile).use { it.read(magic) }
        }.getOrDefault(-1)
        if (readMagic < 12) return false

        val head4 = String(magic, 0, 4, Charsets.US_ASCII)
        val tail4 = String(magic, 8, 4, Charsets.US_ASCII)

        return when {
            head4 == "RIFF" && tail4 == "WAVE" -> decodeRiffWaveToMono16Wav(inputFile, outputWavFile)
            head4 == "FORM" && (tail4 == "AIFF" || tail4 == "AIFC") -> decodeAiffToMono16Wav(inputFile, outputWavFile, isAifc = tail4 == "AIFC")
            else -> false
        }
    }

    private fun readFullyUpTo(input: InputStream, buf: ByteArray, targetBytes: Int): Int {
        var total = 0
        while (total < targetBytes) {
            val n = input.read(buf, total, targetBytes - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private inline fun withSafeOutputTarget(
        inputFile: File,
        outputWavFile: File,
        block: (targetFile: File) -> Boolean
    ): Boolean {
        val sameFile = runCatching {
            inputFile.canonicalPath == outputWavFile.canonicalPath
        }.getOrDefault(false)
        val targetFile = if (sameFile) {
            outputWavFile.parentFile?.mkdirs()
            File(outputWavFile.parentFile, ".tmp_norm_${System.nanoTime()}.wav")
        } else {
            outputWavFile
        }
        var ok = false
        try {
            ok = block(targetFile)
            if (!ok) return false
            if (sameFile) {
                if (outputWavFile.exists() && !outputWavFile.delete()) return false
                if (!targetFile.renameTo(outputWavFile)) {
                    targetFile.copyTo(outputWavFile, overwrite = true)
                    runCatching { targetFile.delete() }
                }
            }
            return outputWavFile.exists() && outputWavFile.length() > 44L
        } finally {
            if (!ok || sameFile) {
                runCatching {
                    if (targetFile.exists() && targetFile.canonicalPath != inputFile.canonicalPath) {
                        targetFile.delete()
                    }
                }
            }
        }
    }

    private inline fun streamDecodedFramesToWav(
        inputFile: File,
        outputWavFile: File,
        dataOffset: Long,
        totalFrames: Long,
        frameSize: Int,
        sampleRate: Int,
        byteOrder: ByteOrder,
        crossinline decodeChunk: (
            rawBuf: ByteArray,
            bb: ByteBuffer,
            framesRead: Int,
            monoOut: FloatArray,
            writer: StreamingMono16WavWriter
        ) -> Unit
    ): Boolean {
        return withSafeOutputTarget(inputFile, outputWavFile) { targetFile ->
            FileInputStream(inputFile).use { fis ->
                fis.channel.position(dataOffset)
                BufferedInputStream(fis, STREAM_IO_BUFFER_BYTES).use { bis ->
                    StreamingMono16WavWriter(targetFile, sampleRate).use { writer ->
                        val framesPerChunk = (STREAM_IO_BUFFER_BYTES / frameSize).coerceIn(1, STREAM_CHUNK_FRAMES)
                        val rawBuf = ByteArray(framesPerChunk * frameSize)
                        val bb = ByteBuffer.wrap(rawBuf).order(byteOrder)
                        val monoChunk = FloatArray(framesPerChunk)
                        var remainingFrames = totalFrames
                        while (remainingFrames > 0L && writer.canAcceptMore()) {
                            val framesToRequest = min(framesPerChunk.toLong(), remainingFrames).toInt()
                            val bytesRequested = framesToRequest * frameSize
                            val bytesRead = readFullyUpTo(bis, rawBuf, bytesRequested)
                            val framesRead = bytesRead / frameSize
                            if (framesRead <= 0) break
                            decodeChunk(rawBuf, bb, framesRead, monoChunk, writer)
                            remainingFrames -= framesRead
                        }
                        writer.finish()
                    }
                }
            }
        }
    }

    private fun decodeRiffWaveToMono16Wav(inputFile: File, outputWavFile: File): Boolean {
        return runCatching {
            val hdr = scanRiffWaveHeader(inputFile) ?: return false
            val formatTag = hdr.formatTag
            val channels = hdr.channels
            val sampleRate = hdr.sampleRate
            val blockAlign = hdr.blockAlign
            val bitsPerSample = hdr.bitsPerSample
            val dataOffset = hdr.dataOffset
            val dataSize = hdr.dataSize

            if (channels !in 1..MAX_CHANNELS || sampleRate !in MIN_INPUT_SAMPLE_RATE..MAX_INPUT_SAMPLE_RATE || dataOffset < 0L || dataSize <= 0L) return false
            // Only PCM (1) or IEEE Float (3) can be decoded directly here
            val supportedBits = when (formatTag) {
                1 -> bitsPerSample == 8 || bitsPerSample == 16 || bitsPerSample == 24 || bitsPerSample == 32
                3 -> bitsPerSample == 32 || bitsPerSample == 64
                else -> false
            }
            if (!supportedBits) return false

            val bytesPerSample = (bitsPerSample / 8).coerceAtLeast(1)
            val frameSize = if (blockAlign >= channels * bytesPerSample) blockAlign else channels * bytesPerSample
            if (frameSize <= 0 || frameSize > STREAM_IO_BUFFER_BYTES) return false

            val totalFrames = dataSize / frameSize
            if (totalFrames <= 0L) return false

            val invChannels = 1f / channels.toFloat()
            streamDecodedFramesToWav(
                inputFile = inputFile,
                outputWavFile = outputWavFile,
                dataOffset = dataOffset,
                totalFrames = totalFrames,
                frameSize = frameSize,
                sampleRate = sampleRate,
                byteOrder = ByteOrder.LITTLE_ENDIAN
            ) { rawBuf, bb, framesRead, monoChunk, writer ->
                if (formatTag == 1 && bitsPerSample == 16 && channels == 1 && frameSize == 2 && !writer.needsResample) {
                    writer.writeRawMono16Le(rawBuf, 0, framesRead * 2)
                } else {
                    for (f in 0 until framesRead) {
                        val frameBase = f * frameSize
                        var sum = 0f
                        for (ch in 0 until channels) {
                            val base = frameBase + ch * bytesPerSample
                            val sampleVal = when {
                                formatTag == 3 && bitsPerSample == 32 -> bb.getFloat(base)
                                formatTag == 3 && bitsPerSample == 64 -> bb.getDouble(base).toFloat()
                                formatTag == 1 && bitsPerSample == 8 -> {
                                    val u = rawBuf[base].toInt() and 0xFF
                                    (u - 128) / 128f
                                }
                                formatTag == 1 && bitsPerSample == 16 -> {
                                    bb.getShort(base).toFloat() / 32768f
                                }
                                formatTag == 1 && bitsPerSample == 24 -> {
                                    val b0 = rawBuf[base].toInt() and 0xFF
                                    val b1 = rawBuf[base + 1].toInt() and 0xFF
                                    val b2 = rawBuf[base + 2].toInt() // sign-extended
                                    val v24 = (b2 shl 16) or (b1 shl 8) or b0
                                    v24.toFloat() / 8388608f
                                }
                                formatTag == 1 && bitsPerSample == 32 -> {
                                    (bb.getInt(base).toDouble() / 2147483648.0).toFloat()
                                }
                                else -> 0f
                            }
                            sum += if (sampleVal.isFinite()) sampleVal else 0f
                        }
                        monoChunk[f] = (sum * invChannels).coerceIn(-1f, 1f)
                    }
                    writer.writeMonoFloats(monoChunk, framesRead)
                }
            }
        }.getOrDefault(false)
    }

    private fun decodeAiffToMono16Wav(inputFile: File, outputWavFile: File, isAifc: Boolean): Boolean {
        return runCatching {
            var channels = 0
            var numSampleFrames = 0L
            var sampleSizeBits = 0
            var sampleRate = 0
            var compressionType = "NONE"
            var ssndDataOffset = -1L
            var ssndDataBytes = 0L

            RandomAccessFile(inputFile, "r").use { raf ->
                raf.seek(12L)
                val chunkHdr = ByteArray(8)
                while (raf.filePointer + 8 <= raf.length()) {
                    if (raf.read(chunkHdr) != 8) break
                    val id = String(chunkHdr, 0, 4, Charsets.US_ASCII)
                    val sz = ByteBuffer.wrap(chunkHdr, 4, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                    val start = raf.filePointer
                    if (id == "COMM" && sz >= 18L) {
                        val comm = ByteArray(min(sz, 64L).toInt())
                        raf.readFully(comm)
                        val bb = ByteBuffer.wrap(comm).order(ByteOrder.BIG_ENDIAN)
                        channels = bb.short.toInt() and 0xFFFF
                        numSampleFrames = bb.int.toLong() and 0xFFFFFFFFL
                        sampleSizeBits = bb.short.toInt() and 0xFFFF
                        val ext80 = ByteArray(10)
                        bb.get(ext80)
                        sampleRate = parseIeeeExtended80BitSampleRate(ext80)
                        if (isAifc && comm.size >= 22) {
                            compressionType = String(comm, 18, 4, Charsets.US_ASCII)
                        }
                    } else if (id == "SSND" && sz >= 8L && ssndDataOffset < 0L) {
                        val offset = raf.readInt().toLong() and 0xFFFFFFFFL
                        raf.readInt() // blockSize
                        val candidateOffset = raf.filePointer + offset
                        ssndDataOffset = candidateOffset
                        ssndDataBytes = min(
                            (sz - 8L - offset).coerceAtLeast(0L),
                            (raf.length() - candidateOffset).coerceAtLeast(0L)
                        )
                    }
                    val next = start + sz + (sz and 1L)
                    if (next < start || next > raf.length()) break
                    raf.seek(next)
                }
            }

            val isLittleEndianSowt = compressionType.equals("sowt", ignoreCase = true)
            val isUnsignedRaw8 = isAifc && compressionType.equals("raw ", ignoreCase = true)
            val isUncompressedBig = compressionType == "NONE" || isUnsignedRaw8 || compressionType.equals("twos", ignoreCase = true)
            if (!isLittleEndianSowt && !isUncompressedBig) return false
            if (channels !in 1..MAX_CHANNELS || sampleRate !in MIN_INPUT_SAMPLE_RATE..MAX_INPUT_SAMPLE_RATE || ssndDataOffset < 0L || ssndDataBytes <= 0L) return false

            val bytesPerSample = ((sampleSizeBits + 7) / 8).coerceAtLeast(1)
            if (sampleSizeBits <= 0 || bytesPerSample !in 1..4) return false
            val frameSize = channels * bytesPerSample
            if (frameSize <= 0 || frameSize > STREAM_IO_BUFFER_BYTES) return false

            val maxFrames = min(
                if (numSampleFrames > 0L) numSampleFrames else (ssndDataBytes / frameSize),
                ssndDataBytes / frameSize
            )
            if (maxFrames <= 0L) return false

            val invChannels = 1f / channels.toFloat()
            val byteOrder = if (isLittleEndianSowt) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
            streamDecodedFramesToWav(
                inputFile = inputFile,
                outputWavFile = outputWavFile,
                dataOffset = ssndDataOffset,
                totalFrames = maxFrames,
                frameSize = frameSize,
                sampleRate = sampleRate,
                byteOrder = byteOrder
            ) { rawBuf, bb, framesRead, monoChunk, writer ->
                for (f in 0 until framesRead) {
                    val frameBase = f * frameSize
                    var sum = 0f
                    for (ch in 0 until channels) {
                        val base = frameBase + ch * bytesPerSample
                        val v = when (bytesPerSample) {
                            1 -> if (isUnsignedRaw8) {
                                ((rawBuf[base].toInt() and 0xFF) - 128) / 128f
                            } else {
                                rawBuf[base].toFloat() / 128f
                            }
                            2 -> bb.getShort(base).toFloat() / 32768f
                            3 -> {
                                val v24 = if (isLittleEndianSowt) {
                                    ((rawBuf[base + 2].toInt()) shl 16) or
                                        ((rawBuf[base + 1].toInt() and 0xFF) shl 8) or
                                        (rawBuf[base].toInt() and 0xFF)
                                } else {
                                    ((rawBuf[base].toInt()) shl 16) or
                                        ((rawBuf[base + 1].toInt() and 0xFF) shl 8) or
                                        (rawBuf[base + 2].toInt() and 0xFF)
                                }
                                v24.toFloat() / 8388608f
                            }
                            4 -> (bb.getInt(base).toDouble() / 2147483648.0).toFloat()
                            else -> 0f
                        }
                        sum += v
                    }
                    monoChunk[f] = (sum * invChannels).coerceIn(-1f, 1f)
                }
                writer.writeMonoFloats(monoChunk, framesRead)
            }
        }.getOrDefault(false)
    }

    private fun parseIeeeExtended80BitSampleRate(bytes: ByteArray): Int {
        if (bytes.size < 10) return 0
        val sign = (bytes[0].toInt() and 0x80) != 0
        if (sign) return 0
        val expon = ((bytes[0].toInt() and 0x7F) shl 8) or (bytes[1].toInt() and 0xFF)
        var hiMant = 0L
        for (i in 2..5) {
            hiMant = (hiMant shl 8) or (bytes[i].toLong() and 0xFFL)
        }
        var loMant = 0L
        for (i in 6..9) {
            loMant = (loMant shl 8) or (bytes[i].toLong() and 0xFFL)
        }
        if (expon == 0 && hiMant == 0L && loMant == 0L) return 0
        if (expon == 0x7FFF) return 0 // Inf / NaN
        val mantissa = hiMant.toDouble() + (loMant.toDouble() / 4294967296.0)
        val value = mantissa * 2.0.pow((expon - 16383 - 31).toDouble())
        if (!value.isFinite() || value <= 0.0 || value > Int.MAX_VALUE.toDouble()) return 0
        return value.roundToInt()
    }

    fun resampleIfOutOfBounds(samples: FloatArray, srcRate: Int): Pair<FloatArray, Int> {
        require(srcRate in MIN_INPUT_SAMPLE_RATE..MAX_INPUT_SAMPLE_RATE) {
            "Unsupported input sample rate: $srcRate (expected $MIN_INPUT_SAMPLE_RATE..$MAX_INPUT_SAMPLE_RATE)"
        }
        if (srcRate in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE || samples.size < 2) {
            return samples to srcRate.coerceIn(MIN_SAMPLE_RATE, MAX_SAMPLE_RATE)
        }
        val targetRate = DEFAULT_TARGET_RATE
        val srcSamples = if (srcRate > targetRate) {
            // Apply zero-phase Hann-windowed Sinc low-pass anti-aliasing FIR filter before downsampling
            val fc = 0.45 * targetRate.toDouble() / srcRate.toDouble()
            val halfTaps = (2.0 / fc).roundToInt().coerceIn(8, 32)
            val kernel = DoubleArray(halfTaps * 2 + 1)
            var kernelSum = 0.0
            for (k in -halfTaps..halfTaps) {
                val sinc = if (k == 0) {
                    2.0 * fc
                } else {
                    kotlin.math.sin(2.0 * kotlin.math.PI * fc * k) / (kotlin.math.PI * k)
                }
                val win = 0.5 * (1.0 + kotlin.math.cos(kotlin.math.PI * k / halfTaps))
                val wVal = sinc * win
                kernel[k + halfTaps] = wVal
                kernelSum += wVal
            }
            val invSum = if (kernelSum > 0.0) 1.0 / kernelSum else 1.0
            for (i in kernel.indices) kernel[i] *= invSum

            val filtered = FloatArray(samples.size)
            val last = samples.lastIndex
            for (i in samples.indices) {
                var acc = 0.0
                for (k in -halfTaps..halfTaps) {
                    val s = samples[(i + k).coerceIn(0, last)]
                    if (s.isFinite()) acc += s.toDouble() * kernel[k + halfTaps]
                }
                filtered[i] = acc.toFloat()
            }
            filtered
        } else {
            samples
        }

        val ratio = srcRate.toDouble() / targetRate.toDouble()
        val rawLen = if (ratio.isFinite() && ratio > 0.0) srcSamples.size / ratio else srcSamples.size.toDouble()
        val outLen = max(
            1,
            if (rawLen.isFinite()) rawLen.coerceIn(1.0, MAX_RESAMPLE_OUTPUT_SAMPLES.toDouble()).roundToInt() else srcSamples.size
        )
        val out = FloatArray(outLen)
        val lastIdx = srcSamples.lastIndex
        for (i in 0 until outLen) {
            val pos = i * ratio
            val i0 = pos.toInt().coerceIn(0, lastIdx)
            val i1 = min(i0 + 1, lastIdx)
            val frac = (pos - i0).toFloat()
            out[i] = srcSamples[i0] * (1f - frac) + srcSamples[i1] * frac
        }
        return out to targetRate
    }

    fun writeMono16BitWavFromFloats(destFile: File, samples: FloatArray, sampleRate: Int): Boolean {
        if (samples.isEmpty()) return false
        return runCatching {
            destFile.parentFile?.mkdirs()
            val dataBytesLen = samples.size * 2
            val header = buildCanonicalWavHeader(dataBytesLen, sampleRate)
            BufferedOutputStream(FileOutputStream(destFile), 65536).use { bos ->
                bos.write(header)
                val chunk = ByteArray(8192)
                var bytePos = 0
                for (s in samples) {
                    val safeS = if (s.isFinite()) s.coerceIn(-1f, 1f) else 0f
                    val clamped = (safeS * 32767f).roundToInt().coerceIn(-32768, 32767)
                    chunk[bytePos++] = (clamped and 0xFF).toByte()
                    chunk[bytePos++] = ((clamped ushr 8) and 0xFF).toByte()
                    if (bytePos >= chunk.size) {
                        bos.write(chunk, 0, bytePos)
                        bytePos = 0
                    }
                }
                if (bytePos > 0) {
                    bos.write(chunk, 0, bytePos)
                }
            }
            destFile.exists() && destFile.length() > 44L
        }.getOrDefault(false)
    }

    fun writeMono16BitWavFromShorts(destFile: File, samples: ShortArray, sampleRate: Int): Boolean {
        if (samples.isEmpty()) return false
        return runCatching {
            destFile.parentFile?.mkdirs()
            val dataBytesLen = samples.size * 2
            val header = buildCanonicalWavHeader(dataBytesLen, sampleRate)
            BufferedOutputStream(FileOutputStream(destFile), 65536).use { bos ->
                bos.write(header)
                val chunk = ByteArray(8192)
                var bytePos = 0
                for (s in samples) {
                    val v = s.toInt()
                    chunk[bytePos++] = (v and 0xFF).toByte()
                    chunk[bytePos++] = ((v ushr 8) and 0xFF).toByte()
                    if (bytePos >= chunk.size) {
                        bos.write(chunk, 0, bytePos)
                        bytePos = 0
                    }
                }
                if (bytePos > 0) {
                    bos.write(chunk, 0, bytePos)
                }
            }
            destFile.exists() && destFile.length() > 44L
        }.getOrDefault(false)
    }

    fun buildCanonicalWavHeader(pcmDataBytes: Int, sampleRate: Int): ByteArray {
        val totalRiffChunkLen = 36 + pcmDataBytes
        val byteRate = sampleRate * 2 // mono * 16-bit
        val bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(totalRiffChunkLen)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16) // PCM fmt chunk size
        bb.putShort(1) // AudioFormat = 1 (PCM)
        bb.putShort(1) // NumChannels = 1 (Mono)
        bb.putInt(sampleRate)
        bb.putInt(byteRate)
        bb.putShort(2) // BlockAlign = 2
        bb.putShort(16) // BitsPerSample = 16
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(pcmDataBytes)
        return bb.array()
    }

    /**
     * Slices `[startSec, endSec]` from an already-normalized 44-byte canonical 16-bit mono PCM WAV
     * into [outputWavFile] in O(1) seek time without loading the full long audio into memory.
     */
    fun sliceCanonicalMono16Wav(
        canonicalWavFile: File,
        startSec: Double,
        endSec: Double,
        outputWavFile: File
    ): Boolean {
        if (!canonicalWavFile.exists() || !canonicalWavFile.isFile || canonicalWavFile.length() <= 44L) {
            return false
        }
        if (!startSec.isFinite() || !endSec.isFinite() || endSec <= startSec) {
            return false
        }
        val info = inspectWavHeader(canonicalWavFile) ?: return false
        if (!info.isCanonicalMono16Pcm || info.sampleRate <= 0) return false

        val totalDataBytes = min(info.dataSize, (canonicalWavFile.length() - 44L).coerceAtLeast(0L))
        val totalFrames = totalDataBytes / 2L
        if (totalFrames <= 0L) return false

        val startFrame = kotlin.math.floor(startSec.coerceAtLeast(0.0) * info.sampleRate).toLong()
            .coerceIn(0L, totalFrames)
        val endFrame = kotlin.math.ceil(endSec.coerceAtLeast(0.0) * info.sampleRate).toLong()
            .coerceIn(startFrame, totalFrames)
        val sliceFrames = endFrame - startFrame
        if (sliceFrames < 16L) return false

        val sliceBytesLong = sliceFrames * 2L
        if (sliceBytesLong > Int.MAX_VALUE.toLong() - 64L) return false
        val sliceBytes = sliceBytesLong.toInt()

        return runCatching {
            outputWavFile.parentFile?.mkdirs()
            RandomAccessFile(canonicalWavFile, "r").use { raf ->
                raf.seek(44L + startFrame * 2L)
                BufferedOutputStream(FileOutputStream(outputWavFile), 65536).use { bos ->
                    bos.write(buildCanonicalWavHeader(sliceBytes, info.sampleRate))
                    val buf = ByteArray(16384)
                    var remaining = sliceBytes
                    while (remaining > 0) {
                        val toRead = min(buf.size, remaining)
                        val n = raf.read(buf, 0, toRead)
                        if (n <= 0) break
                        bos.write(buf, 0, n)
                        remaining -= n
                    }
                }
            }
            outputWavFile.exists() && outputWavFile.length() > 44L
        }.getOrDefault(false)
    }
}
