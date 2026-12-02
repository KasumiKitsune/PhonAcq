package com.example.audio

import java.util.Locale

enum class AcousticEngineMode(val key: String) {
    AUTO("auto"),
    CLASSIC("classic");

    companion object {
        fun fromKey(raw: String?): AcousticEngineMode {
            val normalized = raw?.trim()?.lowercase(Locale.ROOT)
            return when (normalized) {
                CLASSIC.key, "dsp", "energy" -> CLASSIC
                else -> AUTO
            }
        }
    }
}

data class NeuralVadSegment(
    val startSec: Double,
    val endSec: Double
)

data class NeuralVadResult(
    val segments: List<NeuralVadSegment>,
    val durationSec: Double,
    val usedNeural: Boolean,
    val modelTag: String
)

data class NeuralAlignResult(
    val boundariesSec: List<Double>,
    val unitBoundsSec: List<Pair<Double, Double>>,
    val confidence: Double,
    val usedNeural: Boolean,
    val fallbackReason: String?,
    val acousticProfile: SegAcousticProfile? = null
)

/**
 * Compact 8-channel 100 Hz (10 ms hop) `u8`-quantized `SegNetV2` articulatory & manner profile.
 *
 * Binary wire container (`TGAP`, 24-byte Little-Endian header):
 * `[0..4]="TGAP"`, `[4..6]=version(1)`, `[6..8]=channels(8)`, `[8..10]=hop_ms(10)`,
 * `[10..12]=flags(0)`, `[12..16]=num_frames(u32)`, `[16..24]=origin_sec(f64)`,
 * `[24..24+num_frames*8]=u8 interleaved payload`.
 */
class SegAcousticProfile(
    val numFrames: Int,
    val hopMs: Int,
    val originSec: Double,
    val data: ByteArray
) {
    companion object {
        const val MAGIC = "TGAP"
        const val VERSION = 1
        const val CHANNELS = 8
        const val HEADER_BYTES = 24

        const val CH_VOWEL = 0
        const val CH_NASAL = 1
        const val CH_OBSTRUENT = 2
        const val CH_STOP_CL = 3
        const val CH_LIQUID_GLIDE = 4
        const val CH_VOICING = 5
        const val CH_NASALITY = 6
        const val CH_SONORITY = 7

        private const val INV_255 = 1f / 255f

        fun decodeTgap(bytes: ByteArray): SegAcousticProfile? {
            if (bytes.size < HEADER_BYTES) return null
            if (bytes[0] != 'T'.code.toByte() ||
                bytes[1] != 'G'.code.toByte() ||
                bytes[2] != 'A'.code.toByte() ||
                bytes[3] != 'P'.code.toByte()
            ) {
                return null
            }
            val version = readU16Le(bytes, 4)
            val channels = readU16Le(bytes, 6)
            val hopMs = readU16Le(bytes, 8)
            // bytes[10..12] = flags (reserved)
            val numFramesLong = readU32Le(bytes, 12)
            val originBits = readI64Le(bytes, 16)
            val originSec = java.lang.Double.longBitsToDouble(originBits)

            if (version != VERSION || channels != CHANNELS || hopMs <= 0 || !originSec.isFinite()) {
                return null
            }
            if (numFramesLong < 0L || numFramesLong > Int.MAX_VALUE.toLong()) return null
            val numFrames = numFramesLong.toInt()
            val payloadBytesLong = numFramesLong * CHANNELS.toLong()
            val expectedSizeLong = HEADER_BYTES.toLong() + payloadBytesLong
            if (expectedSizeLong > bytes.size.toLong()) return null

            val payload = bytes.copyOfRange(HEADER_BYTES, expectedSizeLong.toInt())
            return SegAcousticProfile(
                numFrames = numFrames,
                hopMs = hopMs,
                originSec = originSec,
                data = payload
            )
        }

        private fun readU16Le(buf: ByteArray, off: Int): Int {
            return (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)
        }

        private fun readU32Le(buf: ByteArray, off: Int): Long {
            return (buf[off].toLong() and 0xFFL) or
                ((buf[off + 1].toLong() and 0xFFL) shl 8) or
                ((buf[off + 2].toLong() and 0xFFL) shl 16) or
                ((buf[off + 3].toLong() and 0xFFL) shl 24)
        }

        private fun readI64Le(buf: ByteArray, off: Int): Long {
            return (buf[off].toLong() and 0xFFL) or
                ((buf[off + 1].toLong() and 0xFFL) shl 8) or
                ((buf[off + 2].toLong() and 0xFFL) shl 16) or
                ((buf[off + 3].toLong() and 0xFFL) shl 24) or
                ((buf[off + 4].toLong() and 0xFFL) shl 32) or
                ((buf[off + 5].toLong() and 0xFFL) shl 40) or
                ((buf[off + 6].toLong() and 0xFFL) shl 48) or
                ((buf[off + 7].toLong() and 0xFFL) shl 56)
        }

        private fun writeU16Le(buf: ByteArray, off: Int, value: Int) {
            buf[off] = (value and 0xFF).toByte()
            buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
        }

        private fun writeU32Le(buf: ByteArray, off: Int, value: Int) {
            buf[off] = (value and 0xFF).toByte()
            buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
            buf[off + 2] = ((value ushr 16) and 0xFF).toByte()
            buf[off + 3] = ((value ushr 24) and 0xFF).toByte()
        }

        private fun writeI64Le(buf: ByteArray, off: Int, value: Long) {
            buf[off] = (value and 0xFFL).toByte()
            buf[off + 1] = ((value ushr 8) and 0xFFL).toByte()
            buf[off + 2] = ((value ushr 16) and 0xFFL).toByte()
            buf[off + 3] = ((value ushr 24) and 0xFFL).toByte()
            buf[off + 4] = ((value ushr 32) and 0xFFL).toByte()
            buf[off + 5] = ((value ushr 40) and 0xFFL).toByte()
            buf[off + 6] = ((value ushr 48) and 0xFFL).toByte()
            buf[off + 7] = ((value ushr 56) and 0xFFL).toByte()
        }
    }

    val durationSec: Double
        get() = if (numFrames <= 0 || hopMs <= 0) 0.0 else numFrames * (hopMs / 1000.0)

    fun frameTimeSec(frameIdx: Int): Double = originSec + frameIdx * (hopMs / 1000.0)

    fun frameProb(frameIdx: Int, channel: Int): Float {
        if (numFrames <= 0 || channel !in 0 until CHANNELS) return 0f
        val f = frameIdx.coerceIn(0, numFrames - 1)
        val idx = f * CHANNELS + channel
        if (idx < 0 || idx >= data.size) return 0f
        return (data[idx].toInt() and 0xFF) * INV_255
    }

    /**
     * O(1) zero-boxing linear interpolation of [channel] probability at absolute time [tSec].
     */
    fun sample(tSec: Double, channel: Int): Float {
        if (numFrames <= 0 || channel !in 0 until CHANNELS || !tSec.isFinite()) return 0f
        if (numFrames == 1 || hopMs <= 0) return frameProb(0, channel)
        val pos = (tSec - originSec) * (1000.0 / hopMs.toDouble())
        if (pos <= 0.0) return frameProb(0, channel)
        val lastIdx = numFrames - 1
        if (pos >= lastIdx.toDouble()) return frameProb(lastIdx, channel)
        val lo = pos.toInt()
        val hi = (lo + 1).coerceAtMost(lastIdx)
        val loIdx = lo * CHANNELS + channel
        val hiIdx = hi * CHANNELS + channel
        if (hiIdx >= data.size) return frameProb(lo, channel)
        val frac = (pos - lo.toDouble()).toFloat()
        val v0 = (data[loIdx].toInt() and 0xFF) * INV_255
        val v1 = (data[hiIdx].toInt() and 0xFF) * INV_255
        return v0 + (v1 - v0) * frac
    }

    fun encodeTgap(): ByteArray {
        val validFrames = numFrames.coerceAtLeast(0).coerceAtMost(data.size / CHANNELS)
        val payloadLen = validFrames * CHANNELS
        val out = ByteArray(HEADER_BYTES + payloadLen)
        out[0] = 'T'.code.toByte()
        out[1] = 'G'.code.toByte()
        out[2] = 'A'.code.toByte()
        out[3] = 'P'.code.toByte()
        writeU16Le(out, 4, VERSION)
        writeU16Le(out, 6, CHANNELS)
        writeU16Le(out, 8, hopMs.coerceAtLeast(1))
        writeU16Le(out, 10, 0)
        writeU32Le(out, 12, validFrames)
        val safeOrigin = if (originSec.isFinite()) originSec else 0.0
        writeI64Le(out, 16, java.lang.Double.doubleToRawLongBits(safeOrigin))
        if (payloadLen > 0) {
            System.arraycopy(data, 0, out, HEADER_BYTES, payloadLen)
        }
        return out
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SegAcousticProfile) return false
        return numFrames == other.numFrames &&
            hopMs == other.hopMs &&
            originSec.toBits() == other.originSec.toBits() &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = numFrames
        result = 31 * result + hopMs
        result = 31 * result + originSec.hashCode()
        result = 31 * result + data.contentHashCode()
        return result
    }

    override fun toString(): String {
        return "SegAcousticProfile(numFrames=$numFrames, hopMs=$hopMs, originSec=$originSec, bytes=${data.size})"
    }
}

/**
 * 100 Hz (10 ms hop) 3-channel `VadNetV2` frame posteriors paired with unpadded (`pad_ms = 0`)
 * raw hysteresis segments and whole-recording energy floor metadata.
 */
class NeuralVadPosteriors(
    val hopMs: Int,
    val numFrames: Int,
    val durationSec: Double,
    val pVad: ByteArray,
    val pObstruent: ByteArray,
    val pStopCl: ByteArray,
    val rawSegments: List<NeuralVadSegment>,
    val globalNoiseFloorDb: Double,
    val modelTag: String,
    val segments: List<NeuralVadSegment> = rawSegments
) {
    companion object {
        const val CH_VAD = 0
        const val CH_OBSTRUENT = 1
        const val CH_STOP_CL = 2

        private const val INV_255 = 1f / 255f
    }

    fun pVadAt(frame: Int): Float = trackAt(pVad, frame)

    fun pObstruentAt(frame: Int): Float = trackAt(pObstruent, frame)

    fun pStopClAt(frame: Int): Float = trackAt(pStopCl, frame)

    fun sampleAt(tSec: Double, channel: Int): Float {
        val track = when (channel) {
            CH_VAD -> pVad
            CH_OBSTRUENT -> pObstruent
            CH_STOP_CL -> pStopCl
            else -> return 0f
        }
        return sampleAt(tSec, track)
    }

    /**
     * O(1) zero-boxing linear interpolation at absolute time [tSec] over [track],
     * where frame `f` has center `(f + 0.5) * hopMs / 1000.0`.
     */
    fun sampleAt(tSec: Double, track: ByteArray): Float {
        val validFrames = numFrames.coerceAtMost(track.size)
        if (validFrames <= 0 || !tSec.isFinite()) return 0f
        if (validFrames == 1 || hopMs <= 0) return (track[0].toInt() and 0xFF) * INV_255
        val pos = tSec * (1000.0 / hopMs.toDouble()) - 0.5
        if (pos <= 0.0) return (track[0].toInt() and 0xFF) * INV_255
        val lastIdx = validFrames - 1
        if (pos >= lastIdx.toDouble()) return (track[lastIdx].toInt() and 0xFF) * INV_255
        val lo = pos.toInt()
        val hi = (lo + 1).coerceAtMost(lastIdx)
        val frac = (pos - lo.toDouble()).toFloat()
        val v0 = (track[lo].toInt() and 0xFF) * INV_255
        val v1 = (track[hi].toInt() and 0xFF) * INV_255
        return v0 + (v1 - v0) * frac
    }

    fun sampleVadAt(tSec: Double): Float = sampleAt(tSec, pVad)

    fun sampleObstruentAt(tSec: Double): Float = sampleAt(tSec, pObstruent)

    fun sampleStopClAt(tSec: Double): Float = sampleAt(tSec, pStopCl)

    private fun trackAt(track: ByteArray, frame: Int): Float {
        val validFrames = numFrames.coerceAtMost(track.size)
        if (validFrames <= 0) return 0f
        val idx = frame.coerceIn(0, validFrames - 1)
        return (track[idx].toInt() and 0xFF) * INV_255
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NeuralVadPosteriors) return false
        return hopMs == other.hopMs &&
            numFrames == other.numFrames &&
            durationSec.toBits() == other.durationSec.toBits() &&
            pVad.contentEquals(other.pVad) &&
            pObstruent.contentEquals(other.pObstruent) &&
            pStopCl.contentEquals(other.pStopCl) &&
            rawSegments == other.rawSegments &&
            globalNoiseFloorDb.toBits() == other.globalNoiseFloorDb.toBits() &&
            modelTag == other.modelTag &&
            segments == other.segments
    }

    override fun hashCode(): Int {
        var result = hopMs
        result = 31 * result + numFrames
        result = 31 * result + durationSec.hashCode()
        result = 31 * result + pVad.contentHashCode()
        result = 31 * result + pObstruent.contentHashCode()
        result = 31 * result + pStopCl.contentHashCode()
        result = 31 * result + rawSegments.hashCode()
        result = 31 * result + globalNoiseFloorDb.hashCode()
        result = 31 * result + modelTag.hashCode()
        result = 31 * result + segments.hashCode()
        return result
    }

    override fun toString(): String {
        return "NeuralVadPosteriors(hopMs=$hopMs, numFrames=$numFrames, durationSec=$durationSec, rawSegments=${rawSegments.size}, globalNoiseFloorDb=$globalNoiseFloorDb, modelTag=$modelTag)"
    }
}

data class NeuralSnapResult(
    val snappedTimeSec: Double,
    val originalTimeSec: Double,
    val deltaMs: Double,
    val confidence: Double,
    val snapped: Boolean
)

data class TextSplitPriorPlan(
    val units: List<String>,
    val durationWeights: List<Double>,
    val acousticClasses: List<String>,
    val granularity: String
)

/**
 * Compile-time type-safe wrapper for unmodified archival field-recording PCM (`[-1.0, 1.0]`).
 *
 * Acoustic measurements sensitive to spectral/harmonic distortion (F1-F3 formants, wideband
 * spectrogram, jitter/shimmer, HNR/CPP, creaky voice, CoG) must accept [RawFieldPcm] only
 * and must never consume [AuxDenoisedPcm].
 */
@JvmInline
value class RawFieldPcm(val samples: FloatArray)

/**
 * Non-destructive in-memory auxiliary denoised PCM copy (`[-1.0, 1.0]`).
 *
 * Strictly restricted to high-noise auxiliary F0 recovery and never written back to archival WAVs.
 */
class AuxDenoisedPcm internal constructor(
    val samples: FloatArray,
    val sourceSnrDb: Float,
    val engineTag: String = "rnnoise-0.5.2"
)

/**
 * Frame-level neural fundamental frequency (F0) track from embedded `SwiftF0` (`.tgnn v3`).
 *
 * Frame `i` sits at `startOffsetSec + i * hopSec` (default `hopSec = 0.016`, i.e. 62.5 Hz).
 */
data class NeuralPitchTrack(
    val hopSec: Double,
    val startOffsetSec: Double,
    val f0Hz: FloatArray,
    val confidence: FloatArray,
    val modelTag: String
) {
    val numFrames: Int
        get() = minOf(f0Hz.size, confidence.size)

    fun frameTimeSec(index: Int): Double = startOffsetSec + index * hopSec

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NeuralPitchTrack) return false
        return hopSec.toBits() == other.hopSec.toBits() &&
            startOffsetSec.toBits() == other.startOffsetSec.toBits() &&
            f0Hz.contentEquals(other.f0Hz) &&
            confidence.contentEquals(other.confidence) &&
            modelTag == other.modelTag
    }

    override fun hashCode(): Int {
        var result = hopSec.hashCode()
        result = 31 * result + startOffsetSec.hashCode()
        result = 31 * result + f0Hz.contentHashCode()
        result = 31 * result + confidence.contentHashCode()
        result = 31 * result + modelTag.hashCode()
        return result
    }
}
