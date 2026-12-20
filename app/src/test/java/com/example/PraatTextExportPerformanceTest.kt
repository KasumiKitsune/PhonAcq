package com.example

import com.example.data.Word
import com.example.utils.PraatCollectionExporter
import com.example.utils.TextGridFormatConfig
import com.example.utils.TextGridPreset
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.sin

class PraatTextExportPerformanceTest {

    // Exact pre-optimization baseline double formatter for byte-for-byte parity verification
    private fun baselineFormatPraatDouble(v: Double): String {
        if (!v.isFinite()) return "--undefined--"
        if (v == 0.0) return "0"
        val raw = v.toString().lowercase(Locale.US)
        return if (raw.endsWith(".0") && !raw.contains('e')) {
            raw.substring(0, raw.length - 2)
        } else {
            raw
        }
    }

    private fun baselineWriteWavAsTextSound2(
        writer: BufferedWriter,
        itemIndex: Int,
        objectName: String,
        wavFile: File,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        audioFormat: Int,
        frameCount: Int,
        dataOffset: Long = 44L
    ) {
        val safeName = PraatCollectionExporter.escapePraatTextString(
            PraatCollectionExporter.sanitizePraatObjectName(objectName)
        )
        val dx = 1.0 / sampleRate
        val xmax = frameCount * dx
        val x1 = 0.5 * dx
        writer.write("    item [$itemIndex]:\n")
        writer.write("        class = \"Sound 2\" \n")
        writer.write("        name = \"$safeName\" \n")
        writer.write("        xmin = 0 \n")
        writer.write("        xmax = ${baselineFormatPraatDouble(xmax)} \n")
        writer.write("        nx = $frameCount \n")
        writer.write("        dx = ${baselineFormatPraatDouble(dx)} \n")
        writer.write("        x1 = ${baselineFormatPraatDouble(x1)} \n")
        writer.write("        ymin = 1 \n")
        writer.write("        ymax = $channels \n")
        writer.write("        ny = $channels \n")
        writer.write("        dy = 1 \n")
        writer.write("        y1 = 1 \n")
        writer.write("        z [] []: \n")

        val bytesPerSample = bitsPerSample / 8
        val bytesPerFrame = channels * bytesPerSample
        val framesPerChunk = (8192 / bytesPerFrame).coerceAtLeast(1)
        val chunkBuf = ByteArray(framesPerChunk * bytesPerFrame)
        val bb = ByteBuffer.wrap(chunkBuf).order(ByteOrder.LITTLE_ENDIAN)

        for (ch in 0 until channels) {
            val rowNum = ch + 1
            writer.write("            z [$rowNum] []:\n")
            var colNum = 1
            BufferedInputStream(FileInputStream(wavFile), 16384).use { bis ->
                var toSkip = dataOffset
                while (toSkip > 0) {
                    val skipped = bis.skip(toSkip)
                    if (skipped > 0) toSkip -= skipped else break
                }
                var framesRemaining = frameCount
                while (framesRemaining > 0) {
                    val targetFrames = minOf(framesRemaining, framesPerChunk)
                    val targetBytes = targetFrames * bytesPerFrame
                    var total = 0
                    while (total < targetBytes) {
                        val r = bis.read(chunkBuf, total, targetBytes - total)
                        if (r <= 0) break
                        total += r
                    }
                    val actualFrames = total / bytesPerFrame
                    for (f in 0 until actualFrames) {
                        val offset = f * bytesPerFrame + ch * bytesPerSample
                        val sample = decodeSample(chunkBuf, bb, offset, bitsPerSample, audioFormat)
                        writer.write("                z [$rowNum] [$colNum] = ${baselineFormatPraatDouble(sample)} \n")
                        colNum++
                    }
                    framesRemaining -= targetFrames
                }
            }
        }
    }

    private fun decodeSample(
        buf: ByteArray,
        bb: ByteBuffer,
        offset: Int,
        bitsPerSample: Int,
        audioFormat: Int
    ): Double {
        return when (bitsPerSample) {
            8 -> ((buf[offset].toInt() and 0xFF) - 128) / 128.0
            16 -> bb.getShort(offset).toInt() / 32768.0
            24 -> {
                val b0 = buf[offset].toInt() and 0xFF
                val b1 = buf[offset + 1].toInt() and 0xFF
                val b2 = buf[offset + 2].toInt()
                val s24 = b0 or (b1 shl 8) or (b2 shl 16)
                s24 / 8388608.0
            }
            32 -> if (audioFormat == 3) {
                val flt = bb.getFloat(offset).toDouble()
                if (flt.isFinite()) flt else 0.0
            } else {
                bb.getInt(offset) / 2147483648.0
            }
            64 -> if (audioFormat == 3) {
                val dbl = bb.getDouble(offset)
                if (dbl.isFinite()) dbl else 0.0
            } else 0.0
            else -> 0.0
        }
    }

    private fun writeSyntheticWav(
        file: File,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        audioFormat: Int,
        frameCount: Int
    ) {
        val bytesPerSample = bitsPerSample / 8
        val blockAlign = channels * bytesPerSample
        val dataSize = frameCount * blockAlign
        val pcm = ByteArray(dataSize)
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)

        for (f in 0 until frameCount) {
            for (ch in 0 until channels) {
                when (bitsPerSample) {
                    8 -> {
                        val v = when {
                            f == 0 -> 128 // 0.0
                            f == 1 -> 0   // -1.0
                            f == 2 -> 255 // near +1.0
                            else -> (128 + (sin((f + ch * 17) * 0.13) * 120.0).toInt()).coerceIn(0, 255)
                        }
                        bb.put(v.toByte())
                    }
                    16 -> {
                        val s: Short = when {
                            f == 0 -> 0
                            f == 1 -> 1       // 3.0517578125e-5 (scientific notation!)
                            f == 2 -> -1      // -3.0517578125e-5
                            f == 3 -> Short.MIN_VALUE // -1.0 -> "-1"
                            f == 4 -> 16384   // 0.5
                            else -> (sin((f + ch * 29) * 0.09) * 28000.0).toInt().toShort()
                        }
                        bb.putShort(s)
                    }
                    24 -> {
                        val s24 = when {
                            f == 0 -> 0
                            f == 1 -> 1       // scientific notation
                            f == 2 -> -8388608 // -1.0 -> "-1"
                            f == 3 -> 4194304  // 0.5
                            else -> (sin((f + ch * 13) * 0.11) * 7000000.0).toInt()
                        }
                        bb.put((s24 and 0xFF).toByte())
                        bb.put(((s24 shr 8) and 0xFF).toByte())
                        bb.put(((s24 shr 16) and 0xFF).toByte())
                    }
                    32 -> if (audioFormat == 3) {
                        val flt = when {
                            f == 0 -> 0.0f
                            f == 1 -> -0.0f
                            f == 2 -> 1.0f
                            f == 3 -> -1.0f
                            f == 4 -> 1.0e-5f
                            f == 5 -> Float.NaN
                            f == 6 -> Float.POSITIVE_INFINITY
                            else -> (sin((f + ch * 19) * 0.07) * 0.85).toFloat()
                        }
                        bb.putFloat(flt)
                    } else {
                        val s32 = when {
                            f == 0 -> 0
                            f == 1 -> 1
                            f == 2 -> Int.MIN_VALUE // -1.0 -> "-1"
                            f == 3 -> 1073741824    // 0.5
                            else -> (sin((f + ch * 23) * 0.08) * 1.8e9).toInt()
                        }
                        bb.putInt(s32)
                    }
                    64 -> {
                        val dbl = when {
                            f == 0 -> 0.0
                            f == 1 -> -0.0
                            f == 2 -> 1.0
                            f == 3 -> -1.0
                            f == 4 -> 1.0e-5
                            f == 5 -> -1.25e-8
                            f == 6 -> Double.NaN
                            f == 7 -> Double.NEGATIVE_INFINITY
                            else -> sin((f + ch * 31) * 0.05) * 0.9
                        }
                        bb.putDouble(dbl)
                    }
                }
            }
        }

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(audioFormat.toShort())
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(sampleRate * blockAlign)
        header.putShort(blockAlign.toShort())
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)

        FileOutputStream(file).use { fos ->
            fos.write(header.array())
            fos.write(pcm)
        }
    }

    @Test
    fun appendPraatDouble_and_formatPraatDouble_handleAllEdgeCasesIdentically() {
        val cases = listOf(
            0.0 to "0",
            -0.0 to "0",
            Double.NaN to "--undefined--",
            Double.POSITIVE_INFINITY to "--undefined--",
            Double.NEGATIVE_INFINITY to "--undefined--",
            1.0 to "1",
            -1.0 to "-1",
            42.0 to "42",
            -100.0 to "-100",
            0.5 to "0.5",
            -0.25 to "-0.25",
            1.0E-5 to "1.0e-5",
            -1.0E-5 to "-1.0e-5",
            3.0517578125E-5 to "3.0517578125e-5",
            1.0E10 to "1.0e10",
            -2.5E-12 to "-2.5e-12",
            Double.MIN_VALUE to "4.9e-324",
            Double.MAX_VALUE to "1.7976931348623157e308"
        )

        val reusable = StringBuilder(64)
        for ((value, expected) in cases) {
            assertEquals("formatPraatDouble($value)", expected, PraatCollectionExporter.formatPraatDouble(value))
            assertEquals("baseline parity for $value", baselineFormatPraatDouble(value), PraatCollectionExporter.formatPraatDouble(value))

            // Verify appendPraatDouble with a non-empty prefix to ensure start-offset scanning is exact
            reusable.setLength(0)
            reusable.append("PREFIX_E_1.0=")
            PraatCollectionExporter.appendPraatDouble(reusable, value)
            assertEquals("appendPraatDouble($value)", "PREFIX_E_1.0=$expected", reusable.toString())
        }
    }

    @Test
    fun writeWavAsTextSound2_matchesBaselineByteForByteAcrossAllWavFormats_andRoundTrips() {
        data class WavFormatCase(
            val label: String,
            val channels: Int,
            val bitsPerSample: Int,
            val audioFormat: Int,
            val frameCount: Int
        )

        val cases = listOf(
            WavFormatCase("pcm8_mono", channels = 1, bitsPerSample = 8, audioFormat = 1, frameCount = 513),
            WavFormatCase("pcm16_mono", channels = 1, bitsPerSample = 16, audioFormat = 1, frameCount = 777),
            WavFormatCase("pcm16_stereo", channels = 2, bitsPerSample = 16, audioFormat = 1, frameCount = 411),
            WavFormatCase("pcm24_mono", channels = 1, bitsPerSample = 24, audioFormat = 1, frameCount = 509),
            WavFormatCase("pcm32_mono", channels = 1, bitsPerSample = 32, audioFormat = 1, frameCount = 503),
            WavFormatCase("float32_mono", channels = 1, bitsPerSample = 32, audioFormat = 3, frameCount = 499),
            WavFormatCase("float64_stereo", channels = 2, bitsPerSample = 64, audioFormat = 3, frameCount = 307)
        )

        val sampleRate = 16000
        val cfg = TextGridFormatConfig.fromPreset(TextGridPreset.CHINESE_DIALECT)

        for (c in cases) {
            val wavFile = File.createTempFile("praat_parity_${c.label}_", ".wav")
            try {
                writeSyntheticWav(
                    file = wavFile,
                    sampleRate = sampleRate,
                    channels = c.channels,
                    bitsPerSample = c.bitsPerSample,
                    audioFormat = c.audioFormat,
                    frameCount = c.frameCount
                )

                val word = Word(
                    id = 1L,
                    projectId = 1L,
                    text = "测试_${c.label}",
                    remark = "test",
                    speakerNote = "",
                    groupName = "G1",
                    originalIndex = 0,
                    isRecorded = true,
                    recordingFile = wavFile.name,
                    durationMs = (c.frameCount * 1000L) / sampleRate
                )

                val actualOut = ByteArrayOutputStream()
                assertTrue(
                    "Export failed for ${c.label}",
                    PraatCollectionExporter.exportSingleWordPraatCollection(
                        wavFile = wavFile,
                        word = word,
                        speaker = null,
                        analysis = null,
                        binaryFormat = false,
                        textGridConfig = cfg,
                        targetStream = actualOut
                    )
                )
                val actualBytes = actualOut.toByteArray()
                val actualText = String(actualBytes, Charsets.UTF_8)

                // Extract the Sound 2 item block (from "    item [1]:\n" up to "    item [2]:\n")
                val item1Start = actualText.indexOf("    item [1]:\n")
                val item2Start = actualText.indexOf("    item [2]:\n")
                assertTrue("Expected item [1] and item [2] in ${c.label}", item1Start > 0 && item2Start > item1Start)
                val actualSoundSection = actualText.substring(item1Start, item2Start)

                // Reconstruct the exact baseline Sound 2 section for the same objectName and WAV
                val parsedItems = PraatCollectionExporter.readTextCollection(actualText)
                assertEquals("Expected Sound + TextGrid for ${c.label}", 2, parsedItems.size)
                val parsedSound = parsedItems[0] as PraatCollectionExporter.PraatSoundObject
                assertEquals("Channel count for ${c.label}", c.channels, parsedSound.ny)
                assertEquals("Sample count for ${c.label}", c.frameCount, parsedSound.nx)

                val baselineOut = ByteArrayOutputStream()
                BufferedWriter(OutputStreamWriter(baselineOut, Charsets.UTF_8), 32768).use { bw ->
                    baselineWriteWavAsTextSound2(
                        writer = bw,
                        itemIndex = 1,
                        objectName = parsedSound.objectName,
                        wavFile = wavFile,
                        sampleRate = sampleRate,
                        channels = c.channels,
                        bitsPerSample = c.bitsPerSample,
                        audioFormat = c.audioFormat,
                        frameCount = c.frameCount
                    )
                    bw.flush()
                }
                val baselineSoundBytes = baselineOut.toByteArray()
                val actualSoundBytes = actualSoundSection.toByteArray(Charsets.UTF_8)

                assertArrayEquals(
                    "Byte-for-byte Sound 2 mismatch for ${c.label}",
                    baselineSoundBytes,
                    actualSoundBytes
                )
            } finally {
                wavFile.delete()
            }
        }
    }

    private class CountingNullOutputStream : OutputStream() {
        var byteCount: Long = 0L
        override fun write(b: Int) {
            byteCount++
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            byteCount += len
        }
    }

    @Suppress("DEPRECATION")
    private fun currentThreadAllocatedBytesOrMinusOne(): Long {
        val bean = ManagementFactory.getThreadMXBean()
        if (bean is com.sun.management.ThreadMXBean && bean.isThreadAllocatedMemorySupported) {
            if (!bean.isThreadAllocatedMemoryEnabled) {
                bean.isThreadAllocatedMemoryEnabled = true
            }
            return bean.getThreadAllocatedBytes(Thread.currentThread().id)
        }
        return -1L
    }

    @Test
    fun benchmark_textSound2Export_44100HzMultiSecond_measuresTimeThroughputAndAllocations() {
        val sampleRate = 44100
        val durationSec = 3
        val frameCount = sampleRate * durationSec // 132,300 samples
        val wavFile = File.createTempFile("praat_bench_44100_", ".wav")
        try {
            writeSyntheticWav(
                file = wavFile,
                sampleRate = sampleRate,
                channels = 1,
                bitsPerSample = 16,
                audioFormat = 1,
                frameCount = frameCount
            )
            val wavSpec = requireNotNull(PraatCollectionExporter.scanWavPcmSpec(wavFile))
            val writeMethod = PraatCollectionExporter::class.java.getDeclaredMethod(
                "writeWavAsTextSound2",
                BufferedWriter::class.java,
                Int::class.javaPrimitiveType,
                String::class.java,
                File::class.java,
                PraatCollectionExporter.WavPcmDataSpec::class.java,
                StringBuilder::class.java,
                CharArray::class.java
            ).apply { isAccessible = true }

            val warmupRuns = 3
            val measuredRuns = 5

            // Warmup both paths
            repeat(warmupRuns) {
                val baseSink = CountingNullOutputStream()
                BufferedWriter(OutputStreamWriter(baseSink, Charsets.UTF_8), 32768).use { bw ->
                    baselineWriteWavAsTextSound2(
                        writer = bw,
                        itemIndex = 1,
                        objectName = "SPK01_001_benchmark_word",
                        wavFile = wavFile,
                        sampleRate = sampleRate,
                        channels = 1,
                        bitsPerSample = 16,
                        audioFormat = 1,
                        frameCount = frameCount
                    )
                    bw.flush()
                }
                val optSink = CountingNullOutputStream()
                val lineBuf = StringBuilder(8192 + 128)
                val charBuf = CharArray(8192)
                BufferedWriter(OutputStreamWriter(optSink, Charsets.UTF_8), 32768).use { bw ->
                    writeMethod.invoke(
                        PraatCollectionExporter,
                        bw,
                        1,
                        "SPK01_001_benchmark_word",
                        wavFile,
                        wavSpec,
                        lineBuf,
                        charBuf
                    )
                    bw.flush()
                }
            }

            // Measure baseline writeWavAsTextSound2
            var baseTotalNs = 0L
            var baseTotalAlloc = 0L
            var baseBytesWritten = 0L
            repeat(measuredRuns) {
                val sink = CountingNullOutputStream()
                val allocBefore = currentThreadAllocatedBytesOrMinusOne()
                val t0 = System.nanoTime()
                BufferedWriter(OutputStreamWriter(sink, Charsets.UTF_8), 32768).use { bw ->
                    baselineWriteWavAsTextSound2(
                        writer = bw,
                        itemIndex = 1,
                        objectName = "SPK01_001_benchmark_word",
                        wavFile = wavFile,
                        sampleRate = sampleRate,
                        channels = 1,
                        bitsPerSample = 16,
                        audioFormat = 1,
                        frameCount = frameCount
                    )
                    bw.flush()
                }
                val elapsed = System.nanoTime() - t0
                val allocAfter = currentThreadAllocatedBytesOrMinusOne()
                baseTotalNs += elapsed
                if (allocBefore >= 0 && allocAfter >= allocBefore) {
                    baseTotalAlloc += (allocAfter - allocBefore)
                }
                baseBytesWritten = sink.byteCount
            }

            // Measure optimized writeWavAsTextSound2
            var optTotalNs = 0L
            var optTotalAlloc = 0L
            var optBytesWritten = 0L
            repeat(measuredRuns) {
                val sink = CountingNullOutputStream()
                val allocBefore = currentThreadAllocatedBytesOrMinusOne()
                val t0 = System.nanoTime()
                val lineBuf = StringBuilder(8192 + 128)
                val charBuf = CharArray(8192)
                BufferedWriter(OutputStreamWriter(sink, Charsets.UTF_8), 32768).use { bw ->
                    writeMethod.invoke(
                        PraatCollectionExporter,
                        bw,
                        1,
                        "SPK01_001_benchmark_word",
                        wavFile,
                        wavSpec,
                        lineBuf,
                        charBuf
                    )
                    bw.flush()
                }
                val elapsed = System.nanoTime() - t0
                val allocAfter = currentThreadAllocatedBytesOrMinusOne()
                optTotalNs += elapsed
                if (allocBefore >= 0 && allocAfter >= allocBefore) {
                    optTotalAlloc += (allocAfter - allocBefore)
                }
                optBytesWritten = sink.byteCount
            }

            val totalSamples = frameCount.toLong() * measuredRuns
            val baseMs = baseTotalNs / 1_000_000.0 / measuredRuns
            val optMs = optTotalNs / 1_000_000.0 / measuredRuns
            val baseSamplesPerSec = totalSamples / (baseTotalNs / 1_000_000_000.0)
            val optSamplesPerSec = totalSamples / (optTotalNs / 1_000_000_000.0)
            val baseBytesPerSample = baseTotalAlloc.toDouble() / totalSamples
            val optBytesPerSample = optTotalAlloc.toDouble() / totalSamples

            println(
                String.format(
                    Locale.US,
                    "[PraatTextExportBenchmark] fixture=%d samples (%ds @ %d Hz), runs=%d\n" +
                        "  Baseline : avg=%.2f ms, throughput=%.0f samples/s, alloc=%d B (%.1f B/sample), out=%d B\n" +
                        "  Optimized: avg=%.2f ms, throughput=%.0f samples/s, alloc=%d B (%.1f B/sample), out=%d B\n" +
                        "  Speedup  : %.2fx | Alloc reduction: %.1f%%",
                    frameCount, durationSec, sampleRate, measuredRuns,
                    baseMs, baseSamplesPerSec, baseTotalAlloc / measuredRuns, baseBytesPerSample, baseBytesWritten,
                    optMs, optSamplesPerSec, optTotalAlloc / measuredRuns, optBytesPerSample, optBytesWritten,
                    if (optTotalNs > 0) baseTotalNs.toDouble() / optTotalNs else 0.0,
                    if (baseTotalAlloc > 0) (1.0 - optTotalAlloc.toDouble() / baseTotalAlloc) * 100.0 else 0.0
                )
            )

            assertEquals("Baseline and optimized must emit identical byte counts", baseBytesWritten, optBytesWritten)
            if (baseTotalAlloc > 0 && optTotalAlloc > 0) {
                // On OpenJDK 21+, StringBuilder.append(Double) internally allocates DoubleToDecimal
                // (~118 B/sample), while our optimization removes all ~103 B/sample of string template,
                // lowercase(Locale.US), and substring allocations (~47% total reduction on JDK 21).
                assertTrue(
                    "Expected optimized heap allocations ($optTotalAlloc B) to be < 70% of baseline ($baseTotalAlloc B)",
                    optTotalAlloc < (baseTotalAlloc * 7L) / 10L
                )
            }
        } finally {
            wavFile.delete()
        }
    }
}
