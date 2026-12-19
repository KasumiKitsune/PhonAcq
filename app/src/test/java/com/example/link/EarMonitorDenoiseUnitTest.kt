package com.example.link

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioRecorder
import com.example.i18n.S
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EarMonitorDenoiseUnitTest {

    private class FakeDenoiserBridge(
        private val available: Boolean = true,
        private val transform48k: ((FloatArray) -> FloatArray)? = null
    ) : EarMonitorDenoiserBridge {
        private val nextHandle = AtomicLong(100L)
        val createCount = AtomicInteger(0)
        val processCount = AtomicInteger(0)
        val destroyedHandles = CopyOnWriteArrayList<Long>()
        @Volatile
        var onFrameProcessed: (() -> Unit)? = null

        override fun hasDenoiser(): Boolean = available

        override fun createStream48k(): Long {
            if (!available) return 0L
            createCount.incrementAndGet()
            return nextHandle.incrementAndGet()
        }

        override fun processFrame48k(handle: Long, frame480: FloatArray): FloatArray? {
            if (handle == 0L || frame480.size != LiveEarMonitorPlayer.FRAME_48K_SAMPLES) return null
            processCount.incrementAndGet()
            val out = transform48k?.invoke(frame480) ?: frame480.copyOf()
            onFrameProcessed?.invoke()
            return out
        }

        override fun destroyStream48k(handle: Long) {
            if (handle != 0L) {
                destroyedHandles.add(handle)
            }
        }
    }

    private fun testContext(): Context = ApplicationProvider.getApplicationContext()

    @Test
    fun resampler3x_exactFrameLengthsAndDcPreservation() {
        val resampler = EarMonitorResampler3x()
        val posDc = ShortArray(160) { 6554 } // ~0.20 full-scale
        val negDc = ShortArray(160) { -8192 } // -0.25 full-scale
        val frame48k = FloatArray(480)
        val roundTrip16k = ShortArray(160)

        // Positive DC across two consecutive frames
        repeat(2) {
            resampler.upsample160To480(posDc, frame48k)
            assertEquals(480, frame48k.size)
            val expectedFloat = 6554f / 32768f
            for (s in frame48k) {
                assertEquals(expectedFloat, s, 1e-4f)
            }
            resampler.decimate480To160(frame48k, roundTrip16k)
            assertEquals(160, roundTrip16k.size)
            for (s in roundTrip16k) {
                assertTrue("Expected ~6554, got $s", abs(s - 6554) <= 2)
            }
        }

        // Reset and verify negative DC preservation
        resampler.reset()
        resampler.upsample160To480(negDc, frame48k)
        val expectedNeg = -8192f / 32768f
        for (s in frame48k) {
            assertEquals(expectedNeg, s, 1e-4f)
        }
        resampler.decimate480To160(frame48k, roundTrip16k)
        for (s in roundTrip16k) {
            assertTrue("Expected ~-8192, got $s", abs(s + 8192) <= 2)
        }
    }

    @Test
    fun resampler3x_sineWaveFrequencyAndAmplitudeFidelity() {
        val resampler = EarMonitorResampler3x()
        val freqHz = 1000.0
        val amp = 12000.0
        val frame48k = FloatArray(480)
        val out16k = ShortArray(160)

        val steadyOutputs = ArrayList<Short>(160 * 3)
        for (frameIdx in 0 until 4) {
            val in16k = ShortArray(160) { i ->
                val sampleIdx = frameIdx * 160 + i
                (amp * sin(2.0 * PI * freqHz * sampleIdx / 16000.0)).roundToInt().toShort()
            }
            resampler.upsample160To480(in16k, frame48k)
            assertEquals(480, frame48k.size)

            // Verify 48kHz upsampled waveform matches 1000Hz sine RMS (~amp/32768 / sqrt(2))
            if (frameIdx >= 1) {
                var sumSq48 = 0.0
                for (v in frame48k) sumSq48 += v * v
                val rms48 = sqrt(sumSq48 / frame48k.size)
                val expectedRms48 = (amp / 32768.0) / sqrt(2.0)
                assertTrue(
                    "48kHz upsampled RMS=$rms48 deviated from expected $expectedRms48",
                    abs(rms48 - expectedRms48) / expectedRms48 < 0.08
                )
            }

            resampler.decimate480To160(frame48k, out16k)
            assertEquals(160, out16k.size)
            if (frameIdx >= 1) {
                for (s in out16k) steadyOutputs.add(s)
            }
        }

        // Verify steady-state 16kHz round-trip RMS & dominant 1000Hz correlation (allowing 2.08-sample causal FIR delay)
        var sumSqOut = 0.0
        for (s in steadyOutputs) sumSqOut += s.toDouble() * s.toDouble()
        val rmsOut = sqrt(sumSqOut / steadyOutputs.size)
        val expectedRms = amp / sqrt(2.0)
        assertTrue(
            "16kHz round-trip RMS=$rmsOut deviated from expected $expectedRms",
            abs(rmsOut - expectedRms) / expectedRms < 0.12
        )

        // Zero-crossing period check: 30 ms at 1000 Hz => 30 full cycles => ~60 zero crossings
        var zeroCrossings = 0
        for (i in 1 until steadyOutputs.size) {
            val prev = steadyOutputs[i - 1].toInt()
            val cur = steadyOutputs[i].toInt()
            if ((prev < 0 && cur >= 0) || (prev > 0 && cur <= 0)) {
                zeroCrossings++
            }
        }
        assertTrue("Expected ~60 zero crossings in 30 ms of 1000 Hz, got $zeroCrossings", zeroCrossings in 58..62)
    }

    @Test
    fun boundedRingBuffer_64msOverflowDropsOldestAndBoundsLatency() {
        assertEquals(1024, LiveEarMonitorPlayer.RING_CAPACITY_SAMPLES_16K)
        val ring = BoundedPcmRingBuffer(LiveEarMonitorPlayer.RING_CAPACITY_SAMPLES_16K)

        // Write 4 chunks of 400 samples = 1600 samples (> 1024 capacity -> 576 oldest samples dropped)
        var seq = 0
        repeat(4) {
            val chunk = ShortArray(400) { (seq++).toShort() }
            ring.write(chunk)
        }

        assertEquals(1024, ring.available())
        assertEquals(576L, ring.droppedSamples())

        val out = ShortArray(1024)
        assertTrue(ring.readNonBlocking(out, 0, 1024))
        assertEquals(0, ring.available())
        for (i in 0 until 1024) {
            assertEquals((576 + i).toShort(), out[i])
        }

        // Single oversized write (> 1024) keeps only the newest 1024 samples
        val huge = ShortArray(2048) { (10000 + it).toShort() }
        val dropped = ring.write(huge)
        assertEquals(1024, dropped)
        assertEquals(1024, ring.available())
        assertTrue(ring.readNonBlocking(out, 0, 1024))
        for (i in 0 until 1024) {
            assertEquals((10000 + 1024 + i).toShort(), out[i])
        }
    }

    @Test
    fun denoiseHandleLifecycle_concurrentReleasePreventsDoubleFree() {
        val bridge = FakeDenoiserBridge(available = true)
        val processedLatch = CountDownLatch(1)
        bridge.onFrameProcessed = { processedLatch.countDown() }

        val writtenFrames = CopyOnWriteArrayList<ShortArray>()
        val player = LiveEarMonitorPlayer(
            context = testContext(),
            denoiserBridge = bridge,
            audioWriter = { buf, off, len ->
                writtenFrames.add(buf.copyOfRange(off, off + len))
            },
            headphoneChecker = { true }
        )

        assertTrue(player.setMonitoringEnabled(true))
        assertTrue(player.setDenoiseEnabled(true))
        player.feed16kHzPcmFrame(ShortArray(160) { 1000 })
        assertTrue("Worker should process frame and allocate native handle", processedLatch.await(2, TimeUnit.SECONDS))

        val handleBeforeRelease = player.currentDenoiseHandleForTest()
        assertTrue("Native handle must be non-zero while active", handleBeforeRelease != 0L)

        // Race 8 threads calling every lifecycle teardown path concurrently
        val threads = 8
        val startBarrier = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        for (i in 0 until threads) {
            Thread {
                try {
                    startBarrier.await()
                    when (i % 5) {
                        0 -> player.setDenoiseEnabled(false)
                        1 -> player.stop()
                        2 -> player.stopTrack()
                        3 -> player.release()
                        else -> player.releaseNativeHandleOnce()
                    }
                } finally {
                    doneLatch.countDown()
                }
            }.start()
        }
        startBarrier.countDown()
        assertTrue(doneLatch.await(3, TimeUnit.SECONDS))
        assertTrue(player.awaitLifecycleTasksForTest(2_000L))

        assertEquals(0L, player.currentDenoiseHandleForTest())
        assertEquals(1, bridge.createCount.get())
        assertEquals(listOf(handleBeforeRelease), bridge.destroyedHandles.toList())
    }

    @Test
    fun defaultOffAndPassthrough_andUnavailableFallback() {
        // 1. Default OFF: passthrough writes exact raw samples and never allocates denoiser handle
        val availableBridge = FakeDenoiserBridge(available = true) { frame480 ->
            // Scale by 0.5 in fake denoiser so denoised output is distinguishable from raw passthrough
            FloatArray(frame480.size) { idx -> frame480[idx] * 0.5f }
        }
        val outputs = CopyOnWriteArrayList<ShortArray>()
        val player = LiveEarMonitorPlayer(
            context = testContext(),
            denoiserBridge = availableBridge,
            audioWriter = { buf, off, len ->
                outputs.add(buf.copyOfRange(off, off + len))
            },
            headphoneChecker = { true }
        )

        assertFalse("Denoise must default to OFF", player.isDenoiseEnabled.value)
        assertTrue(player.setMonitoringEnabled(true))

        val rawFrame = ShortArray(160) { 4000 }
        player.feed16kHzPcmFrame(rawFrame)
        assertEquals(1, outputs.size)
        assertArrayEquals(rawFrame, outputs[0])
        assertEquals(0, availableBridge.createCount.get())
        assertEquals(0, availableBridge.processCount.get())

        // 2. Enable denoise mid-stream -> routes through 480-sample bridge; disable -> destroys handle once & returns to passthrough
        val processedLatch = CountDownLatch(1)
        availableBridge.onFrameProcessed = { processedLatch.countDown() }
        assertTrue(player.setDenoiseEnabled(true))
        assertTrue(player.isDenoiseEnabled.value)
        player.feed16kHzPcmFrame(rawFrame)
        assertTrue(processedLatch.await(2, TimeUnit.SECONDS))
        // Wait briefly for worker writeOutputSamples
        val deadline = System.currentTimeMillis() + 1000L
        while (outputs.size < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(2, outputs.size)
        assertEquals(
            "Clear Monitor should output direct 48 kHz frames (480 samples) without redundant decimation",
            LiveEarMonitorPlayer.FRAME_48K_SAMPLES,
            outputs[1].size
        )
        assertTrue("Denoised output should reflect 0.5x fake denoiser gain (~2000)", abs(outputs[1][80] - 2000) <= 50)

        assertTrue(player.setDenoiseEnabled(false))
        assertFalse(player.isDenoiseEnabled.value)
        assertTrue("Monitoring should remain active when only Clear Monitor is toggled off", player.isMonitoringEnabled.value)
        assertTrue(player.awaitLifecycleTasksForTest(2_000L))
        assertEquals(1, availableBridge.destroyedHandles.size)

        player.feed16kHzPcmFrame(rawFrame)
        assertEquals(3, outputs.size)
        assertArrayEquals(rawFrame, outputs[2])
        player.release()

        // 3. Unavailable native denoiser degrades gracefully to passthrough without errors
        val unavailableBridge = FakeDenoiserBridge(available = false)
        val fallbackOutputs = CopyOnWriteArrayList<ShortArray>()
        val fallbackPlayer = LiveEarMonitorPlayer(
            context = testContext(),
            denoiserBridge = unavailableBridge,
            audioWriter = { buf, off, len ->
                fallbackOutputs.add(buf.copyOfRange(off, off + len))
            },
            headphoneChecker = { true }
        )
        assertFalse(fallbackPlayer.isDenoiserAvailable())
        assertFalse(fallbackPlayer.setDenoiseEnabled(true))
        assertFalse(fallbackPlayer.isDenoiseEnabled.value)
        assertTrue(fallbackPlayer.setMonitoringEnabled(true))
        fallbackPlayer.feed16kHzPcmFrame(rawFrame)
        assertEquals(1, fallbackOutputs.size)
        assertArrayEquals(rawFrame, fallbackOutputs[0])
        assertEquals(0, unavailableBridge.createCount.get())
        fallbackPlayer.release()
    }

    @Test
    fun wirelessLinkCoordinator_defaultOffAndZeroJargonUiStrings() {
        val ctx = testContext()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val stubBridge = object : WirelessLinkHostBridge {
            override val sharedRecorder = AudioRecorder()
            override fun buildCurrentSessionSnapshot(
                activeMicOwner: ActiveMicOwner,
                policy: PromptDisplayPolicy,
                overrideIsRecording: Boolean?,
                sessionCode: String,
                latestCoaching: PromptCoachingFeedback?,
                includeWordList: Boolean
            ): RemoteSessionSnapshot = RemoteSessionSnapshot(policy = policy)

            override fun performLocalStartRecording() {}
            override fun performLocalStopRecording() {}
            override suspend fun performLocalStopRecordingAwait(tailHangoverMs: Long): CompletedHostTakeInfo? = null
            override fun performLocalSelectSeqPos(seqPos: Int) {}
            override fun performLocalNextWord(): Boolean = false
            override fun performLocalPrevWord(): Boolean = false
            override fun performLocalJumpNextUnrecorded(): Boolean = false
            override fun performLocalToggleShuffle() {}
            override fun performLocalSetShuffleEnabled(enabled: Boolean) {}
            override fun performLocalSetShufflingMode(modeName: String) {}
            override fun performLocalReshuffle() {}
            override fun performLocalSelectProject(projectId: Long) {}
            override fun performLocalSelectSpeaker(speakerId: Long) {}
            override fun performLocalCreateSpeaker(name: String, gender: String, age: Int, dialect: String) {}
            override fun performLocalToggleQualityFlag(wordId: Long) {}
            override fun performLocalUpdateSpeakerNote(wordId: Long, newNote: String) {}
            override fun resolveRecordedWavFile(projectId: Long, wordId: Long, speakerId: Long): File? = null
            override suspend fun ingestRemoteRecordedWav(
                projectId: Long,
                wordId: Long,
                speakerId: Long,
                tempWavFile: File
            ): String = "正常"
        }

        val coordinator = WirelessLinkCoordinator(ctx, stubBridge, scope)
        try {
            assertFalse("Coordinator monitorDenoiseEnabled must default to false", coordinator.monitorDenoiseEnabled.value)
            coordinator.onRecordPermissionGranted()
            coordinator.cancelOrDisconnect(notifyPeer = false)
            assertFalse(coordinator.isProjectHost.value)
            assertEquals(0, coordinator.hostingTcpPort.value)
            assertEquals(LinkRole.STANDALONE, coordinator.activeRole.value)
            assertFalse(coordinator.sessionSnapshot.value.hasSnapshotArrived)
        } finally {
            coordinator.release()
            scope.cancel()
        }

        // Bilingual zero-jargon UI copy assertions
        assertEquals("清晰降噪监听", S.wireless.chipClearMonitor)
        assertEquals("Clear Monitor", S.wireless.chipClearMonitorEn)
        assertEquals("仅监听辅助，原声无损保存", S.wireless.clearMonitorHint)
        assertTrue(S.wireless.clearMonitorHintEn.isNotBlank())

        val uiTexts = listOf(
            S.wireless.chipClearMonitor,
            S.wireless.chipClearMonitorEn,
            S.wireless.clearMonitorHint,
            S.wireless.clearMonitorHintEn
        )
        val forbiddenJargon = listOf("rnnoise", "nnnoiseless", "jni", "48khz", "48 khz", "16khz", "16 khz", "fir", "stft", "dsp")
        for (text in uiTexts) {
            val lower = text.lowercase()
            for (jargon in forbiddenJargon) {
                assertFalse("UI string '$text' must not contain technical jargon '$jargon'", lower.contains(jargon))
            }
        }
    }

    @Test
    fun jitterPrebufferWatermark_waitsForThreeFramesBeforeDraining() {
        val ring = BoundedPcmRingBuffer(LiveEarMonitorPlayer.RING_CAPACITY_SAMPLES_16K)
        val drainedCount = AtomicInteger(0)
        val startedLatch = CountDownLatch(1)
        val drainedLatch = CountDownLatch(1)
        val keepRunning = AtomicBoolean(true)

        val reader = Thread {
            val out = ShortArray(LiveEarMonitorPlayer.RING_CAPACITY_SAMPLES_16K)
            startedLatch.countDown()
            val n = ring.readAvailableBlocking(
                dst = out,
                minSamplesToStart = LiveEarMonitorPlayer.JITTER_PREBUFFER_SAMPLES_16K
            ) { keepRunning.get() }
            drainedCount.set(n)
            drainedLatch.countDown()
        }
        reader.start()
        assertTrue(startedLatch.await(1, TimeUnit.SECONDS))

        // Feed 2 frames (320 samples < 480 watermark): reader must still wait
        ring.write(ShortArray(LiveEarMonitorPlayer.FRAME_16K_SAMPLES) { 100 })
        ring.write(ShortArray(LiveEarMonitorPlayer.FRAME_16K_SAMPLES) { 200 })
        assertFalse("Should not drain before 30 ms (480 samples) watermark", drainedLatch.await(80, TimeUnit.MILLISECONDS))

        // Feed 3rd frame (reaches 480 samples): reader should immediately drain all 480 samples
        ring.write(ShortArray(LiveEarMonitorPlayer.FRAME_16K_SAMPLES) { 300 })
        assertTrue("Should drain once 30 ms jitter pre-buffer watermark is met", drainedLatch.await(1, TimeUnit.SECONDS))
        assertEquals(LiveEarMonitorPlayer.JITTER_PREBUFFER_SAMPLES_16K, drainedCount.get())
        keepRunning.set(false)
        ring.wakeAll()
        reader.join(500)
    }

    @Test
    fun boundedRingBuffer_48kTo16kSwitchDoesNotDeadlockAndCarriesSampleRate() {
        val ring = BoundedPcmRingBuffer(LiveEarMonitorPlayer.RING_CAPACITY_SAMPLES_48K)
        // Put ring into 48 kHz mode with fewer than 1440 samples so reader blocks on 48 kHz watermark
        ring.write(
            src = ShortArray(LiveEarMonitorPlayer.FRAME_48K_SAMPLES) { 999 },
            sampleRate = LiveEarMonitorPlayer.DENOISE_SAMPLE_RATE,
            maxBufferedSamples = LiveEarMonitorPlayer.RING_CAPACITY_SAMPLES_48K
        )

        val drainedCount = AtomicInteger(0)
        val drainedRate = AtomicInteger(0)
        val firstSample = AtomicInteger(0)
        val startedLatch = CountDownLatch(1)
        val drainedLatch = CountDownLatch(1)
        val keepRunning = AtomicBoolean(true)

        val reader = Thread {
            val out = ShortArray(LiveEarMonitorPlayer.RING_CAPACITY_SAMPLES_48K)
            val outRate = IntArray(1)
            startedLatch.countDown()
            while (keepRunning.get()) {
                val rateBeforeRead = ring.currentSampleRate()
                val minStart = if (rateBeforeRead == LiveEarMonitorPlayer.DENOISE_SAMPLE_RATE) {
                    LiveEarMonitorPlayer.JITTER_PREBUFFER_SAMPLES_48K
                } else {
                    LiveEarMonitorPlayer.JITTER_PREBUFFER_SAMPLES_16K
                }
                val n = ring.readAvailableBlocking(
                    dst = out,
                    minSamplesToStart = minStart,
                    expectedSampleRate = rateBeforeRead,
                    outSampleRate = outRate
                ) { keepRunning.get() }
                if (n <= 0) {
                    if (!keepRunning.get() || Thread.currentThread().isInterrupted) break
                    continue
                }
                drainedCount.set(n)
                drainedRate.set(outRate[0])
                firstSample.set(out[0].toInt())
                drainedLatch.countDown()
                break
            }
        }
        reader.start()
        assertTrue(startedLatch.await(1, TimeUnit.SECONDS))
        // Reader must still be waiting for 48 kHz watermark (1440 > 480)
        assertFalse(drainedLatch.await(80, TimeUnit.MILLISECONDS))

        // Switch producer to 16 kHz capped at 1024 samples (< 1440); must wake reader & recompute minStart=480
        repeat(3) { idx ->
            ring.write(
                src = ShortArray(LiveEarMonitorPlayer.FRAME_16K_SAMPLES) { (123 + idx).toShort() },
                sampleRate = LiveEarMonitorPlayer.MONITOR_SAMPLE_RATE,
                maxBufferedSamples = LiveEarMonitorPlayer.RING_CAPACITY_SAMPLES_16K
            )
        }

        assertTrue(
            "Reader must not deadlock when switching from 48 kHz to 16 kHz",
            drainedLatch.await(1, TimeUnit.SECONDS)
        )
        assertEquals(LiveEarMonitorPlayer.JITTER_PREBUFFER_SAMPLES_16K, drainedCount.get())
        assertEquals(LiveEarMonitorPlayer.MONITOR_SAMPLE_RATE, drainedRate.get())
        assertEquals(123, firstSample.get())

        keepRunning.set(false)
        ring.wakeAll()
        reader.join(500)
    }

    @Test
    fun lifecycleTeardownAndToggle_returnImmediatelyDuringWorkerStall() {
        val enteredProcessLatch = CountDownLatch(1)
        val releaseStallLatch = CountDownLatch(1)
        val bridge = FakeDenoiserBridge(available = true) { frame480 ->
            enteredProcessLatch.countDown()
            releaseStallLatch.await(2, TimeUnit.SECONDS)
            frame480.copyOf()
        }

        val player = LiveEarMonitorPlayer(
            context = testContext(),
            denoiserBridge = bridge,
            audioWriter = { _, _, _ -> },
            headphoneChecker = { true }
        )
        try {
            assertTrue(player.setMonitoringEnabled(true))
            assertTrue(player.setDenoiseEnabled(true))
            player.feed16kHzPcmFrame(ShortArray(LiveEarMonitorPlayer.FRAME_16K_SAMPLES) { 1200 })
            assertTrue(
                "Denoise worker should enter processFrame48k and hold nativeHandleLock",
                enteredProcessLatch.await(2, TimeUnit.SECONDS)
            )

            // Warm up state flow path, then verify caller returns immediately while worker is stalled.
            val t0 = System.nanoTime()
            assertTrue(player.setDenoiseEnabled(false))
            val denoiseOffElapsedMs = (System.nanoTime() - t0) / 1_000_000.0

            val t1 = System.nanoTime()
            assertTrue(player.emergencyMuteIfUnprotected())
            val muteElapsedMs = (System.nanoTime() - t1) / 1_000_000.0

            val t2 = System.nanoTime()
            player.stopTrack()
            val stopTrackElapsedMs = (System.nanoTime() - t2) / 1_000_000.0

            assertEquals(
                "Caller must return before the stalled denoise worker is unblocked",
                1L,
                releaseStallLatch.count
            )
            assertFalse(player.isDenoiseEnabled.value)
            assertFalse(player.isMonitoringEnabled.value)
            assertEquals(1, player.autoMutedOnDisconnectCount.value)
            assertTrue("setDenoiseEnabled(false) stalled caller: ${denoiseOffElapsedMs}ms", denoiseOffElapsedMs < 50.0)
            assertTrue("emergencyMuteIfUnprotected() stalled caller: ${muteElapsedMs}ms", muteElapsedMs < 50.0)
            assertTrue("stopTrack() stalled caller: ${stopTrackElapsedMs}ms", stopTrackElapsedMs < 50.0)

            releaseStallLatch.countDown()
            assertTrue(player.awaitLifecycleTasksForTest(2_000L))
            assertEquals(0L, player.currentDenoiseHandleForTest())
            assertEquals(1, bridge.createCount.get())
            assertEquals(1, bridge.destroyedHandles.size)
        } finally {
            releaseStallLatch.countDown()
            player.release()
        }
    }

    @Test
    fun rapidMonitoringAndDenoiseToggles_singleNativeHandleDestruction() = runBlocking {
        val bridge = FakeDenoiserBridge(available = true)
        val player = LiveEarMonitorPlayer(
            context = testContext(),
            denoiserBridge = bridge,
            audioWriter = { _, _, _ -> },
            headphoneChecker = { true }
        )
        try {
            val frame = ShortArray(LiveEarMonitorPlayer.FRAME_16K_SAMPLES) { 800 }
            repeat(12) { idx ->
                assertTrue(player.setMonitoringEnabledAsync(true))
                assertTrue(player.setDenoiseEnabled(true))
                player.feed16kHzPcmFrame(frame)
                if (idx % 2 == 0) {
                    assertTrue(player.setDenoiseEnabled(false))
                }
                assertTrue(player.setMonitoringEnabled(false))
            }
            assertTrue(player.awaitLifecycleTasksForTest(3_000L))
            assertFalse(player.isMonitoringEnabled.value)
            assertTrue("Denoise preference persists across setMonitoringEnabled(false)", player.isDenoiseEnabled.value)
            assertEquals(0L, player.currentDenoiseHandleForTest())

            val destroyed = bridge.destroyedHandles.toList()
            assertEquals(
                "Each native handle must be destroyed at most once (no double-free)",
                destroyed.toSet().size,
                destroyed.size
            )
            assertEquals(
                "Every created native handle must be destroyed after stop",
                bridge.createCount.get(),
                destroyed.size
            )
        } finally {
            player.release()
            assertTrue(player.awaitLifecycleTasksForTest(2_000L))
            assertFalse(player.isDenoiseEnabled.value)
        }
    }

    @Test
    fun release_shutsDownExecutorAndSubsequentCallsAreSafeNoOps() = runBlocking {
        val bridge = FakeDenoiserBridge(available = true)
        val processedLatch = CountDownLatch(1)
        bridge.onFrameProcessed = { processedLatch.countDown() }

        val customExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "PhonAcq-EarMonitor-TestLifecycle").apply { isDaemon = true }
        }
        val player = LiveEarMonitorPlayer(
            context = testContext(),
            denoiserBridge = bridge,
            audioWriter = { _, _, _ -> },
            headphoneChecker = { true },
            lifecycleExecutor = customExecutor
        )

        assertTrue(player.setMonitoringEnabledAsync(true))
        assertTrue(player.setDenoiseEnabled(true))
        player.feed16kHzPcmFrame(ShortArray(LiveEarMonitorPlayer.FRAME_16K_SAMPLES) { 500 })
        assertTrue(processedLatch.await(2, TimeUnit.SECONDS))

        val handleBeforeRelease = player.currentDenoiseHandleForTest()
        assertTrue(handleBeforeRelease != 0L)

        player.release()
        assertTrue("release() must shut down lifecycle executor", customExecutor.isShutdown)
        assertTrue(
            "Queued teardown must complete and terminate executor cleanly",
            customExecutor.awaitTermination(2, TimeUnit.SECONDS)
        )
        assertEquals(0L, player.currentDenoiseHandleForTest())
        assertEquals(listOf(handleBeforeRelease), bridge.destroyedHandles.toList())

        // Subsequent lifecycle calls after release must not throw RejectedExecutionException or restart work
        assertFalse(player.setMonitoringEnabled(true))
        assertFalse(player.setMonitoringEnabledAsync(true))
        assertTrue(player.setMonitoringEnabled(false))
        assertFalse(player.setDenoiseEnabled(true))
        assertTrue(player.setDenoiseEnabled(false))
        assertFalse(player.emergencyMuteIfUnprotected())
        player.stop()
        player.stopTrack()
        player.release()

        assertFalse(player.isMonitoringEnabled.value)
        assertFalse(player.isDenoiseEnabled.value)
        assertEquals(1, bridge.createCount.get())
        assertEquals(listOf(handleBeforeRelease), bridge.destroyedHandles.toList())
    }

    @Test
    fun setMonitoringEnabledAsync_runsOnLifecycleExecutorAndGuardsMissingHeadphones() = runBlocking {
        val callerThreadName = Thread.currentThread().name
        val checkerThreadNames = CopyOnWriteArrayList<String>()
        val headphonesConnected = AtomicBoolean(false)

        val player = LiveEarMonitorPlayer(
            context = testContext(),
            denoiserBridge = FakeDenoiserBridge(available = false),
            audioWriter = { _, _, _ -> },
            headphoneChecker = {
                checkerThreadNames.add(Thread.currentThread().name)
                headphonesConnected.get()
            }
        )
        try {
            assertFalse(player.setMonitoringEnabledAsync(enabled = true, forceSpeakerOverride = false))
            assertFalse(player.isMonitoringEnabled.value)
            assertEquals(1, checkerThreadNames.size)
            assertEquals("PhonAcq-EarMonitor-Lifecycle", checkerThreadNames[0])
            assertTrue(checkerThreadNames[0] != callerThreadName)

            assertTrue(player.setMonitoringEnabledAsync(enabled = true, forceSpeakerOverride = true))
            assertTrue(player.isMonitoringEnabled.value)
            assertTrue(player.allowSpeakerOverride.value)

            assertTrue(player.setMonitoringEnabledAsync(enabled = false))
            assertFalse(player.isMonitoringEnabled.value)
            assertTrue(player.awaitLifecycleTasksForTest(2_000L))
        } finally {
            player.release()
            assertTrue(player.awaitLifecycleTasksForTest(2_000L))
        }
    }
}
