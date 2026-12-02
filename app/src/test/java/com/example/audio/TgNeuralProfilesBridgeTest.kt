package com.example.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TgNeuralProfilesBridgeTest {

    @Test
    fun tgapBinaryDecodeEncodeAndLinearInterpolationWorkCorrectly() {
        val numFrames = 4
        val data = ByteArray(numFrames * SegAcousticProfile.CHANNELS)
        // Frame 0: high vowel (255), low nasal (0), voicing (204 ~= 0.8), sonority (255)
        data[0 * 8 + SegAcousticProfile.CH_VOWEL] = 255.toByte()
        data[0 * 8 + SegAcousticProfile.CH_NASAL] = 0.toByte()
        data[0 * 8 + SegAcousticProfile.CH_OBSTRUENT] = 10.toByte()
        data[0 * 8 + SegAcousticProfile.CH_STOP_CL] = 0.toByte()
        data[0 * 8 + SegAcousticProfile.CH_LIQUID_GLIDE] = 15.toByte()
        data[0 * 8 + SegAcousticProfile.CH_VOICING] = 204.toByte()
        data[0 * 8 + SegAcousticProfile.CH_NASALITY] = 25.toByte()
        data[0 * 8 + SegAcousticProfile.CH_SONORITY] = 255.toByte()

        // Frame 1: half vowel (128), rising nasal (102 ~= 0.4), nasality (153 ~= 0.6)
        data[1 * 8 + SegAcousticProfile.CH_VOWEL] = 128.toByte()
        data[1 * 8 + SegAcousticProfile.CH_NASAL] = 102.toByte()
        data[1 * 8 + SegAcousticProfile.CH_VOICING] = 255.toByte()
        data[1 * 8 + SegAcousticProfile.CH_NASALITY] = 153.toByte()
        data[1 * 8 + SegAcousticProfile.CH_SONORITY] = 200.toByte()

        // Frame 2: full nasal (255), vowel (0)
        data[2 * 8 + SegAcousticProfile.CH_VOWEL] = 0.toByte()
        data[2 * 8 + SegAcousticProfile.CH_NASAL] = 255.toByte()
        data[2 * 8 + SegAcousticProfile.CH_NASALITY] = 255.toByte()

        // Frame 3: stop closure (230)
        data[3 * 8 + SegAcousticProfile.CH_STOP_CL] = 230.toByte()

        val originSec = 0.305
        val profile = SegAcousticProfile(
            numFrames = numFrames,
            hopMs = 10,
            originSec = originSec,
            data = data
        )

        val wire = profile.encodeTgap()
        assertEquals(SegAcousticProfile.HEADER_BYTES + numFrames * 8, wire.size)

        // Verify exact 24-byte Little-Endian TGAP header layout
        val bb = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals('T'.code.toByte(), bb.get(0))
        assertEquals('G'.code.toByte(), bb.get(1))
        assertEquals('A'.code.toByte(), bb.get(2))
        assertEquals('P'.code.toByte(), bb.get(3))
        assertEquals(1.toShort(), bb.getShort(4))
        assertEquals(8.toShort(), bb.getShort(6))
        assertEquals(10.toShort(), bb.getShort(8))
        assertEquals(0.toShort(), bb.getShort(10))
        assertEquals(numFrames, bb.getInt(12))
        assertEquals(originSec, bb.getDouble(16), 1e-12)

        val decoded = SegAcousticProfile.decodeTgap(wire)
        assertNotNull(decoded)
        assertEquals(profile, decoded)

        // Exact frame center queries
        assertEquals(1.0f, decoded!!.sample(0.305, SegAcousticProfile.CH_VOWEL), 1e-5f)
        assertEquals(128f / 255f, decoded.sample(0.315, SegAcousticProfile.CH_VOWEL), 1e-5f)
        assertEquals(0.0f, decoded.sample(0.325, SegAcousticProfile.CH_VOWEL), 1e-5f)
        assertEquals(1.0f, decoded.sample(0.325, SegAcousticProfile.CH_NASAL), 1e-5f)
        assertEquals(230f / 255f, decoded.sample(0.335, SegAcousticProfile.CH_STOP_CL), 1e-5f)

        // Exact midpoint linear interpolation between frame 0 (0.305) and frame 1 (0.315)
        val expectedMidVowel = 0.5f * (1.0f + 128f / 255f)
        assertEquals(expectedMidVowel, decoded.sample(0.310, SegAcousticProfile.CH_VOWEL), 1e-5f)
        val expectedQuarterNasal = 0.25f * (102f / 255f)
        assertEquals(expectedQuarterNasal, decoded.sample(0.3075, SegAcousticProfile.CH_NASAL), 1e-5f)

        // Boundary clamping & invalid channel / NaN safety
        assertEquals(1.0f, decoded.sample(0.0, SegAcousticProfile.CH_VOWEL), 1e-5f)
        assertEquals(230f / 255f, decoded.sample(9.9, SegAcousticProfile.CH_STOP_CL), 1e-5f)
        assertEquals(0f, decoded.sample(Double.NaN, SegAcousticProfile.CH_VOWEL), 1e-6f)
        assertEquals(0f, decoded.sample(0.310, 99), 1e-6f)
        assertEquals(0f, decoded.frameProb(0, -1), 1e-6f)

        // Reject malformed TGAP containers
        assertNull(SegAcousticProfile.decodeTgap(ByteArray(12)))
        val badMagic = wire.copyOf().apply { this[0] = 'B'.code.toByte() }
        assertNull(SegAcousticProfile.decodeTgap(badMagic))
        val badVersion = wire.copyOf().apply { this[4] = 2 }
        assertNull(SegAcousticProfile.decodeTgap(badVersion))
        val badChannels = wire.copyOf().apply { this[6] = 4 }
        assertNull(SegAcousticProfile.decodeTgap(badChannels))
        val truncated = wire.copyOf(wire.size - 1)
        assertNull(SegAcousticProfile.decodeTgap(truncated))
    }

    @Test
    fun pureKotlinBase64CodecHandlesAllPaddingAndByteValues() {
        val testLengths = listOf(0, 1, 2, 3, 4, 5, 24, 255, 256, 257)
        for (len in testLengths) {
            val raw = ByteArray(len) { i -> (i and 0xFF).toByte() }
            val enc = AcousticAlignJsonCodec.encodeBase64(raw)
            val dec = AcousticAlignJsonCodec.decodeBase64(enc)
            assertNotNull("decode failed for len=$len", dec)
            assertArrayEquals("roundtrip mismatch for len=$len", raw, dec)
        }

        // Standard RFC 4648 vectors
        assertEquals("TQ==", AcousticAlignJsonCodec.encodeBase64("M".toByteArray(Charsets.US_ASCII)))
        assertEquals("TWE=", AcousticAlignJsonCodec.encodeBase64("Ma".toByteArray(Charsets.US_ASCII)))
        assertEquals("TWFu", AcousticAlignJsonCodec.encodeBase64("Man".toByteArray(Charsets.US_ASCII)))
        assertArrayEquals(
            "Man".toByteArray(Charsets.US_ASCII),
            AcousticAlignJsonCodec.decodeBase64(" TW\nFu ")
        )

        // Malformed Base64 must return null
        assertNull(AcousticAlignJsonCodec.decodeBase64("ABC"))
        assertNull(AcousticAlignJsonCodec.decodeBase64("AB?D"))
        assertNull(AcousticAlignJsonCodec.decodeBase64("A=BC"))
    }

    @Test
    fun alignCodecPreservesLegacyCompatibilityAndDecodesOptionalTgapProfile() {
        val reqDefault = AcousticAlignJsonCodec.encodeAlignRequest(
            startSec = 0.25,
            endSec = 1.15,
            unitCount = 2,
            durationWeights = listOf(1.0, 1.2),
            acousticClasses = listOf("syllable", "syllable"),
            granularity = "syllable"
        )
        assertFalse(reqDefault.contains("includeAcousticProfile"))
        assertFalse(reqDefault.contains("samplesOriginSec"))

        val reqWithProfile = AcousticAlignJsonCodec.encodeAlignRequest(
            startSec = 0.25,
            endSec = 1.15,
            unitCount = 2,
            durationWeights = listOf(1.0, 1.2),
            acousticClasses = listOf("syllable", "syllable"),
            granularity = "syllable",
            includeAcousticProfile = true,
            samplesOriginSec = 0.10
        )
        assertTrue(reqWithProfile.contains("\"includeAcousticProfile\":true"))
        assertTrue(reqWithProfile.contains("\"samplesOriginSec\":0.1"))

        // Legacy 5-arg NeuralAlignResult constructor still compiles and defaults acousticProfile to null
        val legacy = NeuralAlignResult(
            boundariesSec = listOf(0.70),
            unitBoundsSec = listOf(0.25 to 0.70, 0.70 to 1.15),
            confidence = 0.88,
            usedNeural = true,
            fallbackReason = null
        )
        assertNull(legacy.acousticProfile)

        // Legacy JSON response without acousticProfileB64
        val legacyJson = """{"ok":true,"boundariesSec":[0.7],"unitBoundsSec":[[0.25,0.7],[0.7,1.15]],"confidence":0.9,"usedNeural":true,"fallbackReason":null}"""
        val decodedLegacy = AcousticAlignJsonCodec.decodeAlignResult(legacyJson)
        assertNotNull(decodedLegacy)
        assertNull(decodedLegacy!!.acousticProfile)
        assertEquals(listOf(0.7), decodedLegacy.boundariesSec)

        // Upgraded JSON response carrying TGAP Base64 profile
        val sampleData = ByteArray(16).apply {
            this[SegAcousticProfile.CH_VOWEL] = 200.toByte()
            this[8 + SegAcousticProfile.CH_NASAL] = 180.toByte()
        }
        val profile = SegAcousticProfile(numFrames = 2, hopMs = 10, originSec = 0.255, data = sampleData)
        val b64 = AcousticAlignJsonCodec.encodeBase64(profile.encodeTgap())
        val upgradedJson = """{"ok":true,"boundariesSec":[0.7],"unitBoundsSec":[[0.25,0.7],[0.7,1.15]],"confidence":0.91,"usedNeural":true,"fallbackReason":null,"acousticProfileB64":"$b64"}"""
        val decodedUpgraded = AcousticAlignJsonCodec.decodeAlignResult(upgradedJson)
        assertNotNull(decodedUpgraded)
        assertNotNull(decodedUpgraded!!.acousticProfile)
        assertEquals(2, decodedUpgraded.acousticProfile!!.numFrames)
        assertEquals(200f / 255f, decodedUpgraded.acousticProfile!!.frameProb(0, SegAcousticProfile.CH_VOWEL), 1e-5f)
        assertEquals(180f / 255f, decodedUpgraded.acousticProfile!!.frameProb(1, SegAcousticProfile.CH_NASAL), 1e-5f)
    }

    @Test
    fun vadPosteriorsCodecAndSamplingWorkCorrectly() {
        val pVad = byteArrayOf(10, 20, 230.toByte(), 240.toByte(), 15)
        val pObs = byteArrayOf(5, 180.toByte(), 20, 10, 0)
        val pStop = byteArrayOf(0, 0, 12, 160.toByte(), 0)

        val json = """{
            "ok": true,
            "hopMs": 10,
            "numFrames": 5,
            "durationSec": 0.05,
            "pVadB64": "${AcousticAlignJsonCodec.encodeBase64(pVad)}",
            "pObstruentB64": "${AcousticAlignJsonCodec.encodeBase64(pObs)}",
            "pStopClB64": "${AcousticAlignJsonCodec.encodeBase64(pStop)}",
            "rawSegments": [{"startSec": 0.02, "endSec": 0.04}],
            "segments": [{"startSec": 0.0, "endSec": 0.05}],
            "globalNoiseFloorDb": -54.25,
            "modelTag": "tgrid-vad-1.0"
        }"""

        val post = AcousticAlignJsonCodec.decodeVadPosteriors(json)
        assertNotNull(post)
        assertEquals(10, post!!.hopMs)
        assertEquals(5, post.numFrames)
        assertEquals(0.05, post.durationSec, 1e-9)
        assertEquals(-54.25, post.globalNoiseFloorDb, 1e-6)
        assertEquals("tgrid-vad-1.0", post.modelTag)

        // rawSegments preserves unpadded bounds separately from padded segments
        assertEquals(1, post.rawSegments.size)
        assertEquals(0.02, post.rawSegments[0].startSec, 1e-9)
        assertEquals(0.04, post.rawSegments[0].endSec, 1e-9)
        assertEquals(1, post.segments.size)
        assertEquals(0.0, post.segments[0].startSec, 1e-9)
        assertEquals(0.05, post.segments[0].endSec, 1e-9)

        // Frame & interpolated sampling
        assertEquals(230f / 255f, post.pVadAt(2), 1e-5f)
        assertEquals(180f / 255f, post.pObstruentAt(1), 1e-5f)
        assertEquals(160f / 255f, post.pStopClAt(3), 1e-5f)
        assertEquals(230f / 255f, post.sampleVadAt(0.025), 1e-5f) // center of frame 2
        assertEquals(180f / 255f, post.sampleAt(0.015, NeuralVadPosteriors.CH_OBSTRUENT), 1e-5f)
        assertEquals(
            0.5f * (230f + 240f) / 255f,
            post.sampleVadAt(0.030), // midpoint between frame 2 (0.025) and frame 3 (0.035)
            1e-5f
        )

        // 9-arg constructor compatibility
        val constructed = NeuralVadPosteriors(
            hopMs = 10,
            numFrames = 5,
            durationSec = 0.05,
            pVad = pVad,
            pObstruent = pObs,
            pStopCl = pStop,
            rawSegments = post.rawSegments,
            globalNoiseFloorDb = -54.25,
            modelTag = "tgrid-vad-1.0"
        )
        assertEquals(post.rawSegments, constructed.segments)

        // Length mismatch in Base64 payload must return null
        val badLenJson = """{
            "ok": true,
            "hopMs": 10,
            "numFrames": 10,
            "durationSec": 0.1,
            "pVadB64": "${AcousticAlignJsonCodec.encodeBase64(pVad)}",
            "pObstruentB64": "${AcousticAlignJsonCodec.encodeBase64(pObs)}",
            "pStopClB64": "${AcousticAlignJsonCodec.encodeBase64(pStop)}",
            "rawSegments": [],
            "globalNoiseFloorDb": -60.0,
            "modelTag": "tgrid-vad-1.0"
        }"""
        assertNull(AcousticAlignJsonCodec.decodeVadPosteriors(badLenJson))
    }

    @Test
    fun platformBridgeGracefullyHandlesInvalidInputsWithoutThrowing() {
        assertNull(
            AcousticAlignPlatformBridge.extractAcousticProfileSegV2(
                samples = FloatArray(0),
                sampleRate = 16000,
                samplesOriginSec = 0.0,
                startSec = 0.1,
                endSec = 0.5
            )
        )
        assertNull(
            AcousticAlignPlatformBridge.extractAcousticProfileSegV2(
                samples = FloatArray(1600),
                sampleRate = 16000,
                samplesOriginSec = 0.0,
                startSec = 0.5,
                endSec = 0.1
            )
        )
        assertNull(
            AcousticAlignPlatformBridge.extractAcousticProfileSegV2(
                wavFile = File("Z:/nonexistent/phonacq_missing.wav"),
                startSec = 0.1,
                endSec = 0.5
            )
        )
        assertNull(
            AcousticAlignPlatformBridge.extractVadPosteriorsV2(
                samples = FloatArray(0),
                sampleRate = 16000
            )
        )
        assertNull(
            AcousticAlignPlatformBridge.extractVadPosteriorsV2(
                wavFile = File("Z:/nonexistent/phonacq_missing.wav")
            )
        )
    }
}
