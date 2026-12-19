package com.example

import com.example.audio.BufferedAsyncWavWriter
import com.example.audio.PreRollIsolationGate
import com.example.audio.SpeechTurnVadTracker
import com.example.audio.shortsToLittleEndianBytes
import com.example.audio.writeWavHeaderToRaf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AudioCaptureIsolationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun preRollGate_blocksPreviousWordTailUntilCooldownAndSilenceConfirmed() {
        val gate = PreRollIsolationGate(
            postStopCooldownMs = 240L,
            quietFramesRequiredAfterStop = 2,
            maxPreRollDurationMs = 110
        )
        val rate = 48000
        val loudTail = ShortArray(512) { 2600 } // RMS = 2600 (speaker still finishing previous word)
        val quietAmbient = ShortArray(512) { 80 } // RMS = 80 (clean pause between words)
        val nextWordOnset = ShortArray(512) { 1400 } // RMS = 1400 (new word consonant onset)

        gate.onRecordingStopped(nowMs = 1000L)

        // 1) Within 240ms cooldown: even quiet or loud frames must be discarded
        gate.offerStandbyChunk(loudTail, loudTail.size, rate, nowMs = 1080L, quietRmsCeiling = 420f)
        gate.offerStandbyChunk(quietAmbient, quietAmbient.size, rate, nowMs = 1180L, quietRmsCeiling = 420f)
        assertTrue(gate.consumeForRecordingStart(rate).isEmpty())

        // 2) Past cooldown (t=1300..1500ms), speaker is STILL finishing 2nd half of previous word -> must NOT buffer!
        gate.offerStandbyChunk(loudTail, loudTail.size, rate, nowMs = 1300L, quietRmsCeiling = 420f)
        gate.offerStandbyChunk(loudTail, loudTail.size, rate, nowMs = 1420L, quietRmsCeiling = 420f)
        assertTrue(gate.consumeForRecordingStart(rate).isEmpty())

        // 3) Speaker pauses (2 consecutive quiet chunks confirm word boundary), then begins Word 2
        gate.offerStandbyChunk(quietAmbient, quietAmbient.size, rate, nowMs = 1520L, quietRmsCeiling = 420f)
        gate.offerStandbyChunk(quietAmbient, quietAmbient.size, rate, nowMs = 1540L, quietRmsCeiling = 420f)
        for (i in 0 until 15) {
            gate.offerStandbyChunk(nextWordOnset, nextWordOnset.size, rate, nowMs = 1560L + i * 11L, quietRmsCeiling = 420f)
        }

        val preRoll = gate.consumeForRecordingStart(rate)
        assertTrue(preRoll.isNotEmpty())
        val totalSamples = preRoll.sumOf { it.size }
        val expectedMaxSamples = (rate * 110) / 1000
        assertEquals(expectedMaxSamples, totalSamples)
    }

    @Test
    fun vadTracker_ignoresClickTransientAndPreservesDippingToneAndSecondSyllable() {
        val vad = SpeechTurnVadTracker(
            vadThreshold = 1200f,
            lowVolumeThreshold = 250f,
            silenceDurationMs = 900L
        )

        var t = 0L
        // Button tap transient at t=20ms must NOT arm speech detection
        assertFalse(vad.step(rms = 2500f, frameDurationMs = 23L, nowMs = 20L))
        assertFalse(vad.hasDetectedSpeech)

        // Quiet ambient pause before speaker reads (t=50..600ms)
        t = 50L
        while (t <= 600L) {
            assertFalse(vad.step(rms = 95f, frameDurationMs = 23L, nowMs = t))
            t += 23L
        }
        assertFalse(vad.hasDetectedSpeech)

        // Syllable 1 nucleus (t=623..800ms, sustained > 110ms) -> arms speech detection
        while (t <= 800L) {
            assertFalse(vad.step(rms = 2400f, frameDurationMs = 23L, nowMs = t))
            t += 23L
        }
        assertTrue(vad.hasDetectedSpeech)

        // Dipping tone valley / softer 2nd syllable (rms = 540f, below 1200f but above hysteresis sustain threshold)
        // Even if sustained for 950ms, must NOT prematurely split the word!
        val dipEnd = t + 960L
        while (t <= dipEnd) {
            assertFalse(vad.step(rms = 540f, frameDurationMs = 23L, nowMs = t))
            assertEquals(0f, vad.silenceProgress, 0.001f)
            t += 23L
        }

        // Genuine post-word silence (rms = 85f) for >= 900ms -> triggers auto-advance cleanly
        var triggered = false
        val silenceLimit = t + 1050L
        while (t <= silenceLimit) {
            if (vad.step(rms = 85f, frameDurationMs = 23L, nowMs = t)) {
                triggered = true
                break
            }
            t += 23L
        }
        assertTrue(triggered)
    }

    @Test
    fun bufferedAsyncWavWriter_matchesDirectRafHeaderAndLittleEndianPcm() = runBlocking {
        val sampleRate = 48000
        val frameCount = 40
        val samplesPerFrame = 1024
        val frames = List(frameCount) { frameIdx ->
            ShortArray(samplesPerFrame) { i ->
                when {
                    frameIdx == 0 && i == 0 -> Short.MIN_VALUE
                    frameIdx == 0 && i == 1 -> Short.MAX_VALUE
                    frameIdx == 0 && i == 2 -> (-1).toShort()
                    frameIdx == 0 && i == 3 -> 0
                    frameIdx == 0 && i == 4 -> 1
                    else -> (((frameIdx * 131 + i * 29) % 65536) - 32768).toShort()
                }
            }
        }

        val directFile = File(tempFolder.root, "direct.wav")
        val asyncFile = File(tempFolder.root, "async.wav")

        // Reference direct RandomAccessFile writer (previous implementation)
        val byteBuf = ByteBuffer.allocate(samplesPerFrame * 2).order(ByteOrder.LITTLE_ENDIAN)
        var directPcmBytes = 0L
        RandomAccessFile(directFile, "rw").use { raf ->
            raf.write(ByteArray(44))
            for (frame in frames) {
                byteBuf.clear()
                for (s in frame) byteBuf.putShort(s)
                raf.write(byteBuf.array(), 0, frame.size * 2)
                directPcmBytes += frame.size * 2L
            }
            raf.seek(0L)
            writeWavHeaderToRaf(raf, directPcmBytes, sampleRate)
        }

        // New BufferedAsyncWavWriter
        val writer = BufferedAsyncWavWriter(
            outputFile = asyncFile,
            sampleRate = sampleRate,
            scope = this
        )
        for (frame in frames) {
            writer.enqueue(shortsToLittleEndianBytes(frame, 0, frame.size))
        }
        val writtenPcmBytes = writer.closeAndAwait()

        assertNull(writer.failure)
        assertEquals(directPcmBytes, writtenPcmBytes)
        assertEquals(directPcmBytes, writer.writtenPcmBytes)
        assertEquals(44L + directPcmBytes, asyncFile.length())

        val asyncBytes = asyncFile.readBytes()
        assertArrayEquals(directFile.readBytes(), asyncBytes)
        assertValidWavHeader(asyncBytes, expectedPcmBytes = directPcmBytes, expectedSampleRate = sampleRate)
    }

    @Test
    fun bufferedAsyncWavWriter_zeroAndShortFramesFinalizeValidHeader() = runBlocking {
        val sampleRate = 44100
        val emptyFile = File(tempFolder.root, "empty.wav")
        val emptyWriter = BufferedAsyncWavWriter(
            outputFile = emptyFile,
            sampleRate = sampleRate,
            scope = this
        )
        assertEquals(0L, emptyWriter.closeAndAwait())
        assertNull(emptyWriter.failure)
        assertEquals(44L, emptyFile.length())
        assertValidWavHeader(emptyFile.readBytes(), expectedPcmBytes = 0L, expectedSampleRate = sampleRate)

        val shortFile = File(tempFolder.root, "short.wav")
        val shortWriter = BufferedAsyncWavWriter(
            outputFile = shortFile,
            sampleRate = sampleRate,
            scope = this
        )
        val samples = ShortArray(32) { (it * 512 - 8192).toShort() }
        shortWriter.enqueue(shortsToLittleEndianBytes(samples, 0, samples.size))
        assertEquals(64L, shortWriter.closeAndAwait())
        assertNull(shortWriter.failure)
        assertEquals(44L + 64L, shortFile.length())
        assertValidWavHeader(shortFile.readBytes(), expectedPcmBytes = 64L, expectedSampleRate = sampleRate)
    }

    @Test
    fun bufferedAsyncWavWriter_absorbsTransientStallAndEnforcesBoundedBackpressure() = runBlocking {
        val sampleRate = 48000
        val stallFile = File(tempFolder.root, "stall.wav")
        val stalledOnce = AtomicBoolean(false)
        val stallWriter = BufferedAsyncWavWriter(
            outputFile = stallFile,
            sampleRate = sampleRate,
            scope = this,
            outputStreamFactory = { file ->
                val delegate = FileOutputStream(file)
                object : OutputStream() {
                    override fun write(b: Int) = delegate.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (stalledOnce.compareAndSet(false, true)) {
                            Thread.sleep(150L)
                        }
                        delegate.write(b, off, len)
                    }
                    override fun flush() = delegate.flush()
                    override fun close() = delegate.close()
                }
            }
        )

        val frame = ByteArray(2048) { (it and 0xff).toByte() }
        val startNs = System.nanoTime()
        repeat(40) {
            stallWriter.enqueue(frame.copyOf())
        }
        val enqueueElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        val written = stallWriter.closeAndAwait()

        assertTrue("Expected stall to be absorbed without blocking producer, took ${enqueueElapsedMs}ms", enqueueElapsedMs < 100L)
        assertNull(stallWriter.failure)
        assertEquals(40L * 2048L, written)
        assertValidWavHeader(stallFile.readBytes(), expectedPcmBytes = 40L * 2048L, expectedSampleRate = sampleRate)

        // Verify bounded SUSPEND backpressure when writer is blocked longer than channel capacity
        val bpFile = File(tempFolder.root, "backpressure.wav")
        val streamEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val bpWriter = BufferedAsyncWavWriter(
            outputFile = bpFile,
            sampleRate = sampleRate,
            scope = this,
            channelCapacity = 4,
            outputStreamFactory = { file ->
                streamEntered.countDown()
                releaseWriter.await(5, TimeUnit.SECONDS)
                FileOutputStream(file)
            }
        )

        assertTrue(streamEntered.await(2, TimeUnit.SECONDS))
        // Fill the 4-slot channel buffer immediately
        repeat(4) { bpWriter.enqueue(frame.copyOf()) }

        // 5th enqueue must suspend until writer is released
        val fifthCompleted = AtomicBoolean(false)
        val senderJob = launch(Dispatchers.Default) {
            bpWriter.enqueue(frame.copyOf())
            fifthCompleted.set(true)
        }
        Thread.sleep(40L)
        assertFalse("Expected bounded channel to suspend producer once full", fifthCompleted.get())

        releaseWriter.countDown()
        withTimeout(5_000L) {
            senderJob.join()
        }
        assertTrue(fifthCompleted.get())
        assertEquals(5L * 2048L, bpWriter.closeAndAwait())
        assertValidWavHeader(bpFile.readBytes(), expectedPcmBytes = 5L * 2048L, expectedSampleRate = sampleRate)
    }

    @Test
    fun bufferedAsyncWavWriter_cancellationCleansUpAndFinalizesValidHeader() = runBlocking {
        val sampleRate = 48000
        val cancelFile = File(tempFolder.root, "cancel.wav")
        val firstFlushDone = CountDownLatch(1)
        val allowSecondFlush = CountDownLatch(1)
        val streamClosed = AtomicBoolean(false)
        val flushCount = AtomicInteger(0)

        val captureScope = CoroutineScope(Dispatchers.IO + Job())
        val writer = BufferedAsyncWavWriter(
            outputFile = cancelFile,
            sampleRate = sampleRate,
            scope = captureScope,
            streamBufferSizeBytes = 16 * 1024,
            outputStreamFactory = { file ->
                val delegate = FileOutputStream(file)
                object : OutputStream() {
                    override fun write(b: Int) = delegate.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        val n = flushCount.incrementAndGet()
                        delegate.write(b, off, len)
                        if (n == 1) {
                            firstFlushDone.countDown()
                        } else if (n == 2) {
                            allowSecondFlush.await(2, TimeUnit.SECONDS)
                        }
                    }
                    override fun flush() = delegate.flush()
                    override fun close() {
                        streamClosed.set(true)
                        delegate.close()
                    }
                }
            }
        )

        val frame = ByteArray(2048) { 0x2A }
        // Push enough frames to trigger the first 16 KiB flush and queue more
        repeat(24) {
            writer.enqueue(frame.copyOf())
        }
        assertTrue(firstFlushDone.await(2, TimeUnit.SECONDS))

        // Cancel capture scope mid-stream, then release the blocked write and await finalization
        captureScope.cancel(CancellationException("Simulated stop/cancel"))
        allowSecondFlush.countDown()
        val flushedPcm = withTimeout(5_000L) {
            writer.closeAndAwait()
        }

        assertTrue("Expected underlying stream to be closed on cancellation", streamClosed.get())
        assertTrue("Expected at least some flushed PCM bytes", flushedPcm > 0L)
        assertEquals(44L + flushedPcm, cancelFile.length())
        assertValidWavHeader(cancelFile.readBytes(), expectedPcmBytes = flushedPcm, expectedSampleRate = sampleRate)
    }

    @Test
    fun bufferedAsyncWavWriter_propagatesDiskErrorWithoutHanging() = runBlocking {
        val sampleRate = 48000
        val errorFile = File(tempFolder.root, "disk_error.wav")
        val underlyingWriteCount = AtomicInteger(0)
        val streamClosed = AtomicBoolean(false)

        val writer = BufferedAsyncWavWriter(
            outputFile = errorFile,
            sampleRate = sampleRate,
            scope = this,
            channelCapacity = 8,
            streamBufferSizeBytes = 16 * 1024,
            outputStreamFactory = { file ->
                val delegate = FileOutputStream(file)
                object : OutputStream() {
                    override fun write(b: Int) = delegate.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (underlyingWriteCount.incrementAndGet() >= 2) {
                            throw IOException("ENOSPC: simulated disk full")
                        }
                        delegate.write(b, off, len)
                    }
                    override fun flush() = delegate.flush()
                    override fun close() {
                        streamClosed.set(true)
                        delegate.close()
                    }
                }
            }
        )

        val frame = ByteArray(2048) { 0x11 }
        var caughtIo: IOException? = null
        withTimeout(5_000L) {
            try {
                // Enqueue far more than channel capacity + stream buffer; must fail fast instead of hanging
                repeat(200) {
                    writer.enqueue(frame.copyOf())
                }
            } catch (e: IOException) {
                caughtIo = e
            }
        }

        val flushedPcm = withTimeout(5_000L) {
            writer.closeAndAwait()
        }

        assertNotNull("Expected producer to receive IOException", caughtIo)
        assertNotNull("Expected writer.failure to record IOException", writer.failure)
        assertTrue(writer.failure!!.message!!.contains("ENOSPC"))
        assertTrue("Expected underlying stream to be closed after IOException", streamClosed.get())
        assertTrue("Expected flushed PCM bytes to match first successful flush", flushedPcm > 0L)
        assertEquals(44L + flushedPcm, errorFile.length())
        assertValidWavHeader(errorFile.readBytes(), expectedPcmBytes = flushedPcm, expectedSampleRate = sampleRate)
    }

    @Test
    fun bufferedAsyncWavWriter_stallBenchmarkReducesLatencyAndSyscalls() = runBlocking {
        val sampleRate = 48000
        val frameCount = 96 // 192 KiB (~2.0 s at 48 kHz)
        val frameBytes = 2048 // 1024 shorts
        val stallDurationMs = 150L
        val stallTriggerBytes = 64 * 1024L
        val frames = List(frameCount) { idx ->
            ByteArray(frameBytes) { b -> ((idx * 31 + b) and 0xff).toByte() }
        }

        // BEFORE: Synchronous unbuffered 2 KiB writes on the capture thread
        val beforeFile = File(tempFolder.root, "bench_before.wav")
        val beforeSyscalls = AtomicInteger(0)
        var beforeMaxWriteNs = 0L
        var beforeTotalWriteNs = 0L
        val beforeStalled = AtomicBoolean(false)
        var beforeBytesWritten = 0L

        val beforeStream = object : OutputStream() {
            private val delegate = FileOutputStream(beforeFile)
            override fun write(b: Int) {
                beforeSyscalls.incrementAndGet()
                delegate.write(b)
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                beforeSyscalls.incrementAndGet()
                beforeBytesWritten += len
                if (beforeBytesWritten >= stallTriggerBytes && beforeStalled.compareAndSet(false, true)) {
                    Thread.sleep(stallDurationMs)
                }
                delegate.write(b, off, len)
            }
            override fun flush() = delegate.flush()
            override fun close() = delegate.close()
        }
        beforeStream.use { out ->
            out.write(ByteArray(44))
            for (frame in frames) {
                val t0 = System.nanoTime()
                out.write(frame, 0, frame.size)
                val dt = System.nanoTime() - t0
                beforeTotalWriteNs += dt
                if (dt > beforeMaxWriteNs) beforeMaxWriteNs = dt
            }
        }
        RandomAccessFile(beforeFile, "rw").use { raf ->
            raf.seek(0L)
            writeWavHeaderToRaf(raf, frameCount.toLong() * frameBytes, sampleRate)
        }

        // AFTER: Decoupled BufferedAsyncWavWriter (64-frame bounded channel + 64 KiB BufferedOutputStream)
        val afterFile = File(tempFolder.root, "bench_after.wav")
        val afterSyscalls = AtomicInteger(0)
        val afterStalled = AtomicBoolean(false)
        var afterBytesWritten = 0L
        var afterMaxWriteNs = 0L
        var afterTotalWriteNs = 0L

        val writer = BufferedAsyncWavWriter(
            outputFile = afterFile,
            sampleRate = sampleRate,
            scope = this,
            outputStreamFactory = { file ->
                val delegate = FileOutputStream(file)
                object : OutputStream() {
                    override fun write(b: Int) {
                        afterSyscalls.incrementAndGet()
                        delegate.write(b)
                    }
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        afterSyscalls.incrementAndGet()
                        afterBytesWritten += len
                        if (afterBytesWritten >= stallTriggerBytes && afterStalled.compareAndSet(false, true)) {
                            Thread.sleep(stallDurationMs)
                        }
                        delegate.write(b, off, len)
                    }
                    override fun flush() = delegate.flush()
                    override fun close() = delegate.close()
                }
            }
        )

        for (frame in frames) {
            val t0 = System.nanoTime()
            writer.enqueue(frame)
            val dt = System.nanoTime() - t0
            afterTotalWriteNs += dt
            if (dt > afterMaxWriteNs) afterMaxWriteNs = dt
        }
        val afterWrittenPcm = writer.closeAndAwait()

        val beforeMaxMs = beforeMaxWriteNs / 1_000_000.0
        val beforeTotalMs = beforeTotalWriteNs / 1_000_000.0
        val afterMaxMs = afterMaxWriteNs / 1_000_000.0
        val afterTotalMs = afterTotalWriteNs / 1_000_000.0

        println(
            "WAV Stall Benchmark (96x2KiB, 150ms stall): " +
                "BEFORE maxWrite=${"%.2f".format(beforeMaxMs)}ms total=${"%.2f".format(beforeTotalMs)}ms syscalls=${beforeSyscalls.get()} | " +
                "AFTER maxEnqueue=${"%.2f".format(afterMaxMs)}ms total=${"%.2f".format(afterTotalMs)}ms syscalls=${afterSyscalls.get()}"
        )

        assertNull(writer.failure)
        assertEquals(frameCount.toLong() * frameBytes, afterWrittenPcm)
        assertArrayEquals(beforeFile.readBytes(), afterFile.readBytes())
        assertTrue("Expected baseline to experience the 150ms stall directly (was ${beforeMaxMs}ms)", beforeMaxMs >= 140.0)
        assertTrue("Expected async enqueue to stay unblocked during 150ms stall (was ${afterMaxMs}ms)", afterMaxMs < 50.0)
        assertTrue(
            "Expected buffered stream to coalesce 2KiB writes into far fewer syscalls (before=${beforeSyscalls.get()}, after=${afterSyscalls.get()})",
            afterSyscalls.get() * 10 <= beforeSyscalls.get()
        )
    }

    private fun assertValidWavHeader(wavBytes: ByteArray, expectedPcmBytes: Long, expectedSampleRate: Int) {
        assertTrue("WAV file must be at least 44 bytes", wavBytes.size >= 44)
        assertEquals(44L + expectedPcmBytes, wavBytes.size.toLong())
        val bb = ByteBuffer.wrap(wavBytes, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wavBytes, 0, 4, Charsets.US_ASCII))
        assertEquals((expectedPcmBytes + 36L).toInt(), bb.getInt(4))
        assertEquals("WAVE", String(wavBytes, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wavBytes, 12, 4, Charsets.US_ASCII))
        assertEquals(16, bb.getInt(16))
        assertEquals(1.toShort(), bb.getShort(20)) // PCM
        assertEquals(1.toShort(), bb.getShort(22)) // Mono
        assertEquals(expectedSampleRate, bb.getInt(24))
        assertEquals(expectedSampleRate * 2, bb.getInt(28)) // ByteRate
        assertEquals(2.toShort(), bb.getShort(32)) // BlockAlign
        assertEquals(16.toShort(), bb.getShort(34)) // BitsPerSample
        assertEquals("data", String(wavBytes, 36, 4, Charsets.US_ASCII))
        assertEquals(expectedPcmBytes.toInt(), bb.getInt(40))
    }
}
