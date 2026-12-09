package com.example.audio

import java.util.Locale

/**
 * Low-level JNI entrypoint bound to `tg_jni` (`libtg_jni.so` / `tg_jni.dll` / `libtg_jni.dylib`).
 * Callers should use [AcousticAlignPlatformBridge] rather than invoking this directly.
 */
internal object TgAcousticJni {
    @JvmStatic
    external fun nativeVersionJson(): String?

    @JvmStatic
    external fun nativeModelsInfoJson(): String?

    @JvmStatic
    external fun nativeDetectSpeechVadV2FromPcmJson(
        samples: FloatArray,
        sampleRate: Int,
        optionsJson: String
    ): String?

    @JvmStatic
    external fun nativeDetectSpeechVadV2FromWavJson(
        wavPath: String,
        optionsJson: String
    ): String?

    @JvmStatic
    external fun nativeAlignSplitSegV2FromPcmJson(
        samples: FloatArray,
        sampleRate: Int,
        requestJson: String
    ): String?

    @JvmStatic
    external fun nativeAlignSplitSegV2FromWavJson(
        wavPath: String,
        requestJson: String
    ): String?

    @JvmStatic
    external fun nativeSnapBoundarySegV2FromPcmJson(
        samples: FloatArray,
        sampleRate: Int,
        requestJson: String
    ): String?

    @JvmStatic
    external fun nativeExtractAcousticProfileSegV2FromPcm(
        samples: FloatArray,
        sampleRate: Int,
        samplesOriginSec: Double,
        startSec: Double,
        endSec: Double
    ): ByteArray?

    @JvmStatic
    external fun nativeExtractAcousticProfileSegV2FromWav(
        wavPath: String,
        startSec: Double,
        endSec: Double
    ): ByteArray?

    @JvmStatic
    external fun nativeExtractVadPosteriorsV2FromPcmJson(
        samples: FloatArray,
        sampleRate: Int,
        optionsJson: String
    ): String?

    @JvmStatic
    external fun nativeExtractVadPosteriorsV2FromWavJson(
        wavPath: String,
        optionsJson: String
    ): String?

    /**
     * Compact flat float array wire layout:
     * `[hopSec, startOffsetSec, f0_0, conf_0, f0_1, conf_1, ...]`.
     */
    @JvmStatic
    external fun nativeEstimatePitchSwiftF0FromPcm(
        samples: FloatArray,
        sampleRate: Int
    ): FloatArray?

    /**
     * Non-destructive in-memory offline denoise (`[-1.0, 1.0]` normalized mono PCM).
     */
    @JvmStatic
    external fun nativeDenoiseAuxPcm(
        samples: FloatArray,
        sampleRate: Int
    ): FloatArray?

    @JvmStatic
    external fun nativeDenoiseStreamCreate48k(): Long

    @JvmStatic
    external fun nativeDenoiseStreamProcess48k(
        handle: Long,
        frame480: FloatArray
    ): FloatArray?

    @JvmStatic
    external fun nativeDenoiseStreamProcess48kInto(
        handle: Long,
        inFrame480: FloatArray,
        outFrame480: FloatArray
    ): Boolean

    @JvmStatic
    external fun nativeDenoiseStreamDestroy48k(handle: Long)
}

/**
 * Zero-dependency pure-Kotlin JSON encoder/decoder for `tg-jni` payloads.
 * Works identically on Android ART, Desktop JVM, Robolectric, and plain JUnit without
 * relying on `android.jar` `org.json` stubs.
 */
internal object AcousticAlignJsonCodec {

    fun encodeVadOptions(minSpeechSec: Double?, minSilenceSec: Double?): String {
        val parts = ArrayList<String>(2)
        if (minSpeechSec != null && minSpeechSec.isFinite() && minSpeechSec > 0.0) {
            parts.add("\"minSpeechSec\":${formatNumber(minSpeechSec)}")
        }
        if (minSilenceSec != null && minSilenceSec.isFinite() && minSilenceSec > 0.0) {
            parts.add("\"minSilenceSec\":${formatNumber(minSilenceSec)}")
        }
        return "{${parts.joinToString(",")}}"
    }

    fun encodeAlignRequest(
        startSec: Double,
        endSec: Double,
        unitCount: Int,
        durationWeights: List<Double>?,
        acousticClasses: List<String>?,
        granularity: String,
        includeAcousticProfile: Boolean = false,
        samplesOriginSec: Double = 0.0
    ): String {
        val sb = StringBuilder(224)
        sb.append('{')
        sb.append("\"startSec\":").append(formatNumber(startSec))
        sb.append(",\"endSec\":").append(formatNumber(endSec))
        if (samplesOriginSec.isFinite() && samplesOriginSec != 0.0) {
            sb.append(",\"samplesOriginSec\":").append(formatNumber(samplesOriginSec))
        }
        sb.append(",\"unitCount\":").append(unitCount)
        sb.append(",\"granularity\":\"").append(escapeJsonString(granularity)).append('"')
        if (includeAcousticProfile) {
            sb.append(",\"includeAcousticProfile\":true")
        }
        if (!durationWeights.isNullOrEmpty()) {
            sb.append(",\"durationWeights\":[")
            for (i in durationWeights.indices) {
                if (i > 0) sb.append(',')
                val w = durationWeights[i]
                sb.append(formatNumber(if (w.isFinite() && w > 0.0) w else 1.0))
            }
            sb.append(']')
        }
        if (!acousticClasses.isNullOrEmpty()) {
            sb.append(",\"acousticClasses\":[")
            for (i in acousticClasses.indices) {
                if (i > 0) sb.append(',')
                sb.append('"').append(escapeJsonString(acousticClasses[i])).append('"')
            }
            sb.append(']')
        }
        sb.append('}')
        return sb.toString()
    }

    fun encodeSnapRequest(
        targetTimeSec: Double,
        minTimeSec: Double,
        maxTimeSec: Double,
        maxSnapSec: Double,
        samplesOriginSec: Double = 0.0
    ): String {
        return buildString(160) {
            append('{')
            append("\"targetTimeSec\":").append(formatNumber(targetTimeSec))
            append(",\"minTimeSec\":").append(formatNumber(minTimeSec))
            append(",\"maxTimeSec\":").append(formatNumber(maxTimeSec))
            append(",\"maxSnapSec\":").append(formatNumber(maxSnapSec))
            if (samplesOriginSec.isFinite() && samplesOriginSec != 0.0) {
                append(",\"samplesOriginSec\":").append(formatNumber(samplesOriginSec))
            }
            append('}')
        }
    }

    fun decodeVadResult(json: String): NeuralVadResult? {
        val root = parseJsonObject(json) ?: return null
        if (root["ok"] != true) return null
        val durationSec = (root["durationSec"] as? Number)?.toDouble() ?: return null
        val usedNeural = (root["usedNeural"] as? Boolean) ?: true
        val modelTag = (root["modelTag"] as? String).orEmpty()
        val segs = parseVadSegments(root["segments"] as? List<*>)
        return NeuralVadResult(
            segments = segs,
            durationSec = durationSec,
            usedNeural = usedNeural,
            modelTag = modelTag
        )
    }

    fun decodeVadPosteriors(json: String): NeuralVadPosteriors? {
        val root = parseJsonObject(json) ?: return null
        if (root["ok"] != true) return null
        val hopMs = (root["hopMs"] as? Number)?.toInt() ?: 10
        val numFrames = (root["numFrames"] as? Number)?.toInt() ?: return null
        val durationSec = (root["durationSec"] as? Number)?.toDouble() ?: return null
        if (hopMs <= 0 || numFrames < 0 || !durationSec.isFinite()) return null

        val pVadB64 = root["pVadB64"] as? String ?: return null
        val pObsB64 = root["pObstruentB64"] as? String ?: return null
        val pStopB64 = root["pStopClB64"] as? String ?: return null

        val pVad = decodeBase64(pVadB64) ?: return null
        val pObstruent = decodeBase64(pObsB64) ?: return null
        val pStopCl = decodeBase64(pStopB64) ?: return null
        if (pVad.size != numFrames || pObstruent.size != numFrames || pStopCl.size != numFrames) {
            return null
        }

        val rawSegments = parseVadSegments(root["rawSegments"] as? List<*>)
        val segments = if (root.containsKey("segments")) {
            parseVadSegments(root["segments"] as? List<*>)
        } else {
            rawSegments
        }
        val globalNoiseFloorDb = (root["globalNoiseFloorDb"] as? Number)?.toDouble() ?: -80.0
        val modelTag = (root["modelTag"] as? String).orEmpty()

        return NeuralVadPosteriors(
            hopMs = hopMs,
            numFrames = numFrames,
            durationSec = durationSec,
            pVad = pVad,
            pObstruent = pObstruent,
            pStopCl = pStopCl,
            rawSegments = rawSegments,
            globalNoiseFloorDb = globalNoiseFloorDb,
            modelTag = modelTag,
            segments = segments
        )
    }

    fun decodeAlignResult(json: String): NeuralAlignResult? {
        val root = parseJsonObject(json) ?: return null
        if (root["ok"] != true) return null
        val rawBnds = root["boundariesSec"] as? List<*> ?: emptyList<Any>()
        val boundaries = rawBnds.mapNotNull { (it as? Number)?.toDouble() }
        val rawUnits = root["unitBoundsSec"] as? List<*> ?: emptyList<Any>()
        val unitBounds = ArrayList<Pair<Double, Double>>(rawUnits.size)
        for (item in rawUnits) {
            val pairList = item as? List<*> ?: continue
            if (pairList.size < 2) continue
            val s = (pairList[0] as? Number)?.toDouble() ?: continue
            val e = (pairList[1] as? Number)?.toDouble() ?: continue
            unitBounds.add(s to e)
        }
        val confidence = (root["confidence"] as? Number)?.toDouble() ?: 0.0
        val usedNeural = (root["usedNeural"] as? Boolean) ?: false
        val fallbackReason = root["fallbackReason"] as? String
        val acousticProfile = (root["acousticProfileB64"] as? String)
            ?.takeIf { it.isNotEmpty() }
            ?.let { decodeBase64(it) }
            ?.let { SegAcousticProfile.decodeTgap(it) }
            ?.takeIf { it.numFrames > 0 }
        return NeuralAlignResult(
            boundariesSec = boundaries,
            unitBoundsSec = unitBounds,
            confidence = confidence,
            usedNeural = usedNeural,
            fallbackReason = fallbackReason,
            acousticProfile = acousticProfile
        )
    }

    private fun parseVadSegments(rawSegs: List<*>?): List<NeuralVadSegment> {
        if (rawSegs.isNullOrEmpty()) return emptyList()
        val segs = ArrayList<NeuralVadSegment>(rawSegs.size)
        for (item in rawSegs) {
            val obj = item as? Map<*, *> ?: continue
            val s = (obj["startSec"] as? Number)?.toDouble() ?: continue
            val e = (obj["endSec"] as? Number)?.toDouble() ?: continue
            if (s.isFinite() && e.isFinite() && e > s) {
                segs.add(NeuralVadSegment(s, e))
            }
        }
        return segs
    }

    private val B64_ENCODE_CHARS =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray()

    private val B64_DECODE_TABLE = IntArray(128) { -1 }.apply {
        for (i in B64_ENCODE_CHARS.indices) {
            this[B64_ENCODE_CHARS[i].code] = i
        }
    }

    /**
     * Pure-Kotlin zero-dependency RFC 4648 Base64 encoder (safe on Android API 21+, Desktop JVM, JUnit).
     */
    fun encodeBase64(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val outLen = ((bytes.size + 2) / 3) * 4
        val out = CharArray(outLen)
        var i = 0
        var o = 0
        while (i + 3 <= bytes.size) {
            val n = ((bytes[i].toInt() and 0xFF) shl 16) or
                ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                (bytes[i + 2].toInt() and 0xFF)
            out[o++] = B64_ENCODE_CHARS[(n ushr 18) and 0x3F]
            out[o++] = B64_ENCODE_CHARS[(n ushr 12) and 0x3F]
            out[o++] = B64_ENCODE_CHARS[(n ushr 6) and 0x3F]
            out[o++] = B64_ENCODE_CHARS[n and 0x3F]
            i += 3
        }
        val rem = bytes.size - i
        if (rem == 1) {
            val n = (bytes[i].toInt() and 0xFF) shl 16
            out[o++] = B64_ENCODE_CHARS[(n ushr 18) and 0x3F]
            out[o++] = B64_ENCODE_CHARS[(n ushr 12) and 0x3F]
            out[o++] = '='
            out[o] = '='
        } else if (rem == 2) {
            val n = ((bytes[i].toInt() and 0xFF) shl 16) or
                ((bytes[i + 1].toInt() and 0xFF) shl 8)
            out[o++] = B64_ENCODE_CHARS[(n ushr 18) and 0x3F]
            out[o++] = B64_ENCODE_CHARS[(n ushr 12) and 0x3F]
            out[o++] = B64_ENCODE_CHARS[(n ushr 6) and 0x3F]
            out[o] = '='
        }
        return String(out)
    }

    /**
     * Pure-Kotlin zero-dependency RFC 4648 Base64 decoder (ignores ASCII whitespace).
     */
    fun decodeBase64(encoded: String): ByteArray? {
        if (encoded.isEmpty()) return ByteArray(0)
        // Compact non-whitespace characters
        var validCount = 0
        for (idx in encoded.indices) {
            val c = encoded[idx]
            if (c != ' ' && c != '\n' && c != '\r' && c != '\t') validCount++
        }
        if (validCount == 0) return ByteArray(0)
        if (validCount % 4 != 0) return null

        val clean = CharArray(validCount)
        var k = 0
        for (idx in encoded.indices) {
            val c = encoded[idx]
            if (c != ' ' && c != '\n' && c != '\r' && c != '\t') {
                clean[k++] = c
            }
        }

        val pad = when {
            clean[validCount - 1] == '=' && clean[validCount - 2] == '=' -> 2
            clean[validCount - 1] == '=' -> 1
            else -> 0
        }
        val outLen = (validCount / 4) * 3 - pad
        if (outLen < 0) return null
        val out = ByteArray(outLen)
        var i = 0
        var o = 0
        while (i < validCount) {
            val c0 = clean[i].code
            val c1 = clean[i + 1].code
            val c2 = clean[i + 2].code
            val c3 = clean[i + 3].code
            if (c0 >= 128 || c1 >= 128 || c2 >= 128 || c3 >= 128) return null
            val v0 = B64_DECODE_TABLE[c0]
            val v1 = B64_DECODE_TABLE[c1]
            if (v0 < 0 || v1 < 0) return null

            val isPad2 = c2 == '='.code
            val isPad3 = c3 == '='.code
            if (isPad2 && (!isPad3 || i + 4 != validCount)) return null
            if (isPad3 && i + 4 != validCount) return null

            val v2 = if (isPad2) 0 else B64_DECODE_TABLE[c2]
            val v3 = if (isPad3) 0 else B64_DECODE_TABLE[c3]
            if (v2 < 0 || v3 < 0) return null

            val n = (v0 shl 18) or (v1 shl 12) or (v2 shl 6) or v3
            out[o++] = ((n ushr 16) and 0xFF).toByte()
            if (!isPad2) out[o++] = ((n ushr 8) and 0xFF).toByte()
            if (!isPad3) out[o++] = (n and 0xFF).toByte()
            i += 4
        }
        return out
    }

    fun decodeSnapResult(json: String): NeuralSnapResult? {
        val root = parseJsonObject(json) ?: return null
        if (root["ok"] != true) return null
        val snappedTime = (root["snappedTimeSec"] as? Number)?.toDouble() ?: return null
        val originalTime = (root["originalTimeSec"] as? Number)?.toDouble() ?: return null
        val deltaMs = (root["deltaMs"] as? Number)?.toDouble() ?: ((snappedTime - originalTime) * 1000.0)
        val confidence = (root["confidence"] as? Number)?.toDouble() ?: 0.0
        val snapped = (root["snapped"] as? Boolean) ?: false
        return NeuralSnapResult(
            snappedTimeSec = snappedTime,
            originalTimeSec = originalTime,
            deltaMs = deltaMs,
            confidence = confidence,
            snapped = snapped
        )
    }

    internal data class NativeCapabilities(
        val loaded: Boolean,
        val hasSwiftF0: Boolean,
        val hasDenoiser: Boolean,
        val swiftF0ModelTag: String
    )

    fun decodeVersionCapabilities(versionJson: String): NativeCapabilities {
        val root = parseJsonObject(versionJson)
            ?: return NativeCapabilities(false, false, false, "")
        if (root["ok"] != true) {
            return NativeCapabilities(false, false, false, "")
        }
        val hasSwiftF0 = (root["hasSwiftF0"] as? Boolean) == true
        val hasDenoiser = (root["hasDenoiser"] as? Boolean) == true
        val sf0Tag = (root["swiftF0ModelTag"] as? String).orEmpty()
        return NativeCapabilities(
            loaded = true,
            hasSwiftF0 = hasSwiftF0,
            hasDenoiser = hasDenoiser,
            swiftF0ModelTag = sf0Tag.ifEmpty { if (hasSwiftF0) "swift-f0-v0.3.0-fp16" else "" }
        )
    }

    /**
     * Decode compact flat float wire payload `[hopSec, startOffsetSec, f0_0, conf_0, ...]`
     * returned by [TgAcousticJni.nativeEstimatePitchSwiftF0FromPcm].
     */
    fun decodeSwiftF0Flat(
        flat: FloatArray?,
        startOffsetSec: Double,
        modelTag: String
    ): NeuralPitchTrack? {
        if (flat == null || flat.size < 4 || (flat.size - 2) % 2 != 0) return null
        val rawHop = flat[0].toDouble()
        val rawOffset = flat[1].toDouble()
        if (!rawHop.isFinite() || rawHop <= 0.0 || !rawOffset.isFinite()) return null
        val hopSec = if (kotlin.math.abs(rawHop - 0.016) < 1e-6) 0.016 else rawHop
        val safeBaseOffset = if (startOffsetSec.isFinite()) startOffsetSec else 0.0
        val numFrames = (flat.size - 2) / 2
        val f0Hz = FloatArray(numFrames)
        val confidence = FloatArray(numFrames)
        for (i in 0 until numFrames) {
            val f0 = flat[2 + i * 2]
            val conf = flat[2 + i * 2 + 1]
            f0Hz[i] = if (f0.isFinite() && f0 > 0f) f0 else 0f
            confidence[i] = if (conf.isFinite()) conf.coerceIn(0f, 1f) else 0f
        }
        return NeuralPitchTrack(
            hopSec = hopSec,
            startOffsetSec = safeBaseOffset + rawOffset,
            f0Hz = f0Hz,
            confidence = confidence,
            modelTag = modelTag.ifEmpty { "swift-f0-v0.3.0-fp16" }
        )
    }

    private fun formatNumber(v: Double): String {
        if (!v.isFinite()) return "0.0"
        return String.format(Locale.US, "%.6f", v).trimEnd('0').let {
            if (it.endsWith('.')) "${it}0" else it
        }
    }

    private fun escapeJsonString(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        return sb.toString()
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseJsonObject(raw: String): Map<String, Any?>? {
        val parser = MiniJsonParser(raw)
        val value = runCatching { parser.parseValue() }.getOrNull()
        return value as? Map<String, Any?>
    }

    private class MiniJsonParser(private val src: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            if (pos >= src.length) return null
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> consumeLiteral("true", true)
                'f' -> consumeLiteral("false", false)
                'n' -> consumeLiteral("null", null)
                else -> parseNumber()
            }
        }

        private fun skipWs() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return map
            }
            while (pos < src.length) {
                skipWs()
                val key = parseString()
                skipWs()
                require(pos < src.length && src[pos] == ':')
                pos++
                val value = parseValue()
                map[key] = value
                skipWs()
                if (pos < src.length && src[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < src.length && src[pos] == '}') {
                    pos++
                    break
                }
                throw IllegalArgumentException("Malformed JSON object at $pos")
            }
            return map
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return list
            }
            while (pos < src.length) {
                list.add(parseValue())
                skipWs()
                if (pos < src.length && src[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < src.length && src[pos] == ']') {
                    pos++
                    break
                }
                throw IllegalArgumentException("Malformed JSON array at $pos")
            }
            return list
        }

        private fun parseString(): String {
            require(pos < src.length && src[pos] == '"')
            pos++
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                if (ch == '"') return sb.toString()
                if (ch == '\\') {
                    require(pos < src.length)
                    when (val esc = src[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            val hex = src.substring(pos, pos + 4)
                            sb.append(hex.toInt(16).toChar())
                            pos += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun consumeLiteral(lit: String, value: Any?): Any? {
            require(src.startsWith(lit, pos))
            pos += lit.length
            return value
        }

        private fun parseNumber(): Number {
            val start = pos
            if (pos < src.length && src[pos] == '-') pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }
    }
}
