package com.example.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.example.i18n.S
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Isolates standby pre-roll audio between consecutive word recordings so the tail or second half
 * of a previous word can never bleed into the start of the next recording.
 */
internal class PreRollIsolationGate(
    private val postStopCooldownMs: Long = 240L,
    private val quietFramesRequiredAfterStop: Int = 2,
    private val maxPreRollDurationMs: Int = 110,
    private val noisyEnvFallbackArmMs: Long = 950L
) {
    private val ring = ArrayDeque<ShortArray>(8)
    private var bufferedSamples: Int = 0
    private var lastStopCompletedAtMs: Long = 0L
    private var silenceConfirmedSinceStop: Boolean = true
    private var consecutiveQuietChunks: Int = 0

    @Synchronized
    fun clear() {
        ring.clear()
        bufferedSamples = 0
    }

    @Synchronized
    fun onRecordingStopped(nowMs: Long) {
        ring.clear()
        bufferedSamples = 0
        lastStopCompletedAtMs = nowMs
        silenceConfirmedSinceStop = false
        consecutiveQuietChunks = 0
    }

    @Synchronized
    fun resetForFreshStandby(nowMs: Long) {
        ring.clear()
        bufferedSamples = 0
        if (lastStopCompletedAtMs > 0L && (nowMs - lastStopCompletedAtMs) < noisyEnvFallbackArmMs) {
            silenceConfirmedSinceStop = false
            consecutiveQuietChunks = 0
        } else {
            silenceConfirmedSinceStop = true
            consecutiveQuietChunks = quietFramesRequiredAfterStop
        }
    }

    @Synchronized
    fun offerStandbyChunk(
        samples: ShortArray,
        count: Int,
        sampleRate: Int,
        nowMs: Long,
        quietRmsCeiling: Float
    ) {
        if (count <= 0) return

        if (lastStopCompletedAtMs > 0L) {
            val sinceStopMs = (nowMs - lastStopCompletedAtMs).coerceAtLeast(0L)
            if (sinceStopMs < postStopCooldownMs) {
                ring.clear()
                bufferedSamples = 0
                consecutiveQuietChunks = 0
                return
            }

            if (!silenceConfirmedSinceStop) {
                val rms = computeRms(samples, count)
                if (rms <= quietRmsCeiling) {
                    consecutiveQuietChunks++
                    if (consecutiveQuietChunks >= quietFramesRequiredAfterStop) {
                        silenceConfirmedSinceStop = true
                    }
                } else if (sinceStopMs >= noisyEnvFallbackArmMs) {
                    // Nearly a full second has elapsed since the previous word ended; safe to arm in noisy outdoor sites
                    silenceConfirmedSinceStop = true
                } else {
                    // Speaker is still finishing the tail of the previous word: keep draining and discarding!
                    consecutiveQuietChunks = 0
                    ring.clear()
                    bufferedSamples = 0
                    return
                }

                if (!silenceConfirmedSinceStop) {
                    return
                }
            }
        }

        val copy = samples.copyOf(count)
        ring.addLast(copy)
        bufferedSamples += count
        trimToMaxDuration(sampleRate)
    }

    @Synchronized
    fun consumeForRecordingStart(sampleRate: Int): List<ShortArray> {
        if (!silenceConfirmedSinceStop || ring.isEmpty()) {
            ring.clear()
            bufferedSamples = 0
            return emptyList()
        }
        trimToMaxDuration(sampleRate)
        val out = ring.toList()
        ring.clear()
        bufferedSamples = 0
        return out
    }

    private fun trimToMaxDuration(sampleRate: Int) {
        val maxSamples = ((sampleRate.coerceAtLeast(8000) * maxPreRollDurationMs) / 1000).coerceAtLeast(256)
        while (bufferedSamples > maxSamples && ring.isNotEmpty()) {
            val first = ring.first()
            val excess = bufferedSamples - maxSamples
            if (excess >= first.size) {
                ring.removeFirst()
                bufferedSamples -= first.size
            } else {
                val sliced = first.copyOfRange(excess, first.size)
                ring.removeFirst()
                ring.addFirst(sliced)
                bufferedSamples -= excess
                break
            }
        }
    }

    companion object {
        fun computeRms(samples: ShortArray, count: Int): Float {
            if (count <= 0) return 0f
            var sumSq = 0.0
            val n = minOf(count, samples.size)
            for (i in 0 until n) {
                val v = samples[i].toDouble()
                sumSq += v * v
            }
            return sqrt(sumSq / n).toFloat()
        }
    }
}

/**
 * Dual-threshold Voice Activity Detector with startup click guard and sustained-onset verification
 * so dipping tones (214 / 412) and disyllabic words are never split prematurely across two items.
 */
internal class SpeechTurnVadTracker(
    private val vadThreshold: Float,
    private val lowVolumeThreshold: Float,
    private val silenceDurationMs: Long,
    private val startupClickGuardMs: Long = 85L,
    private val minSustainedSpeechMs: Long = 110L
) {
    var hasDetectedSpeech: Boolean = false
        private set

    var silenceProgress: Float = 0f
        private set

    private var captureStartMs: Long = -1L
    private var accumulatedSpeechMs: Long = 0L
    private var briefOnsetGapMs: Long = 0L
    private var silenceStartMs: Long = 0L
    private var ambientFloorRms: Float = 120f
    private var ambientSamplesCount: Int = 0

    fun step(rms: Float, frameDurationMs: Long, nowMs: Long): Boolean {
        val frameMs = frameDurationMs.coerceIn(5L, 120L)
        if (captureStartMs < 0L) {
            captureStartMs = nowMs
        }
        val elapsedFromStart = (nowMs - captureStartMs).coerceAtLeast(0L)

        if (!hasDetectedSpeech) {
            // Update ambient noise floor estimate on non-speech frames
            if (rms < vadThreshold * 0.65f) {
                ambientFloorRms = if (ambientSamplesCount == 0) {
                    rms.coerceIn(30f, 600f)
                } else {
                    (ambientFloorRms * 0.85f + rms * 0.15f).coerceIn(30f, 600f)
                }
                ambientSamplesCount++
            }

            // Guard against initial button/mouse click transient during first 85ms
            if (elapsedFromStart < startupClickGuardMs && accumulatedSpeechMs == 0L && rms > vadThreshold) {
                return false
            }

            if (rms > vadThreshold) {
                accumulatedSpeechMs += frameMs
                briefOnsetGapMs = 0L
                if (accumulatedSpeechMs >= minSustainedSpeechMs) {
                    hasDetectedSpeech = true
                    silenceStartMs = 0L
                    silenceProgress = 0f
                }
            } else if (accumulatedSpeechMs > 0L) {
                // Allow brief <=65ms aspiration/closure dip during syllable onset without losing speech accumulation
                val onsetContinueFloor = (vadThreshold * 0.45f).coerceAtLeast(lowVolumeThreshold)
                if (rms > onsetContinueFloor) {
                    accumulatedSpeechMs += frameMs
                    if (accumulatedSpeechMs >= minSustainedSpeechMs) {
                        hasDetectedSpeech = true
                        silenceStartMs = 0L
                        silenceProgress = 0f
                    }
                } else {
                    briefOnsetGapMs += frameMs
                    if (briefOnsetGapMs > 65L) {
                        accumulatedSpeechMs = 0L
                        briefOnsetGapMs = 0L
                    }
                }
            }
            return false
        }

        // Hysteresis sustain threshold: prevents dipping tones (214/412) or softer 2nd syllables from counting as silence
        val sustainThreshold = maxOf(
            lowVolumeThreshold * 1.15f,
            ambientFloorRms * 2.2f,
            vadThreshold * 0.36f
        ).coerceAtMost((vadThreshold * 0.75f).coerceAtLeast(lowVolumeThreshold))

        if (rms > sustainThreshold) {
            silenceStartMs = 0L
            silenceProgress = 0f
            return false
        }

        if (silenceStartMs == 0L) {
            silenceStartMs = nowMs
        }
        val silenceElapsed = (nowMs - silenceStartMs).coerceAtLeast(0L)
        val targetSilenceMs = silenceDurationMs.coerceAtLeast(250L)
        silenceProgress = (silenceElapsed.toFloat() / targetSilenceMs.toFloat()).coerceIn(0f, 1f)
        return silenceElapsed >= targetSilenceMs
    }
}

internal fun shortsToLittleEndianBytes(samples: ShortArray, offset: Int, count: Int): ByteArray {
    val out = ByteArray(count * 2)
    var outIdx = 0
    for (i in 0 until count) {
        val sample = samples[offset + i].toInt()
        out[outIdx++] = (sample and 0xff).toByte()
        out[outIdx++] = ((sample shr 8) and 0xff).toByte()
    }
    return out
}

internal fun writeWavHeaderToRaf(raf: RandomAccessFile, pcmDataLength: Long, wavSampleRate: Int) {
    val safePcmLen = pcmDataLength.coerceIn(0L, BufferedAsyncWavWriter.MAX_RIFF_PCM_BYTES)
    val totalDataLen = safePcmLen + 36L
    val safeRate = wavSampleRate.coerceIn(8000, 192000)
    val channels = 1
    val byteRate = safeRate * channels * 16 / 8

    raf.writeBytes("RIFF")
    raf.write(intToLittleEndianBytes(totalDataLen.toInt()))
    raf.writeBytes("WAVE")
    raf.writeBytes("fmt ")
    raf.write(intToLittleEndianBytes(16))
    raf.write(shortToLittleEndianBytes(1.toShort()))
    raf.write(shortToLittleEndianBytes(channels.toShort()))
    raf.write(intToLittleEndianBytes(safeRate))
    raf.write(intToLittleEndianBytes(byteRate))
    raf.write(shortToLittleEndianBytes(2.toShort()))
    val bitsPerSample = 16
    raf.write(shortToLittleEndianBytes(bitsPerSample.toShort()))
    raf.writeBytes("data")
    raf.write(intToLittleEndianBytes(safePcmLen.toInt()))
}

internal fun patchWavHeader(outputFile: File, pcmDataLength: Long, wavSampleRate: Int) {
    RandomAccessFile(outputFile, "rw").use { raf ->
        raf.seek(0L)
        writeWavHeaderToRaf(raf, pcmDataLength, wavSampleRate)
    }
}

private fun intToLittleEndianBytes(value: Int): ByteArray {
    val b = ByteArray(4)
    b[0] = (value and 0xff).toByte()
    b[1] = ((value shr 8) and 0xff).toByte()
    b[2] = ((value shr 16) and 0xff).toByte()
    b[3] = ((value shr 24) and 0xff).toByte()
    return b
}

private fun shortToLittleEndianBytes(value: Short): ByteArray {
    val b = ByteArray(2)
    b[0] = (value.toInt() and 0xff).toByte()
    b[1] = ((value.toInt() shr 8) and 0xff).toByte()
    return b
}

/**
 * Decouples synchronous disk writes from the real-time audio capture loop by queueing PCM chunks
 * through a bounded [Channel] and coalescing them via [BufferedOutputStream] on a dedicated IO
 * writer coroutine, then patching the 44-byte RIFF WAVE header at offset 0 upon completion.
 */
internal class BufferedAsyncWavWriter(
    private val outputFile: File,
    private val sampleRate: Int,
    scope: CoroutineScope,
    private val channelCapacity: Int = DEFAULT_CHANNEL_CAPACITY,
    private val streamBufferSizeBytes: Int = DEFAULT_STREAM_BUFFER_BYTES,
    private val maxPcmBytes: Long = MAX_RIFF_PCM_BYTES,
    private val writerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val outputStreamFactory: (File) -> OutputStream = { file -> FileOutputStream(file) },
    private val headerPatcher: (File, Long, Int) -> Unit = ::patchWavHeader
) {
    private class CountingOutputStream(
        private val delegate: OutputStream
    ) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten += 1L
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len.toLong()
        }

        override fun flush() {
            delegate.flush()
        }

        override fun close() {
            delegate.close()
        }
    }

    private val channel = Channel<ByteArray>(
        capacity = channelCapacity,
        onBufferOverflow = BufferOverflow.SUSPEND
    )
    private val failureRef = AtomicReference<IOException?>(null)
    private val writtenPcmBytesAtomic = AtomicLong(0L)
    private val closed = AtomicBoolean(false)

    val failure: IOException?
        get() = failureRef.get()

    val writtenPcmBytes: Long
        get() = writtenPcmBytesAtomic.get()

    private val writerJob: Job = scope.launch(writerDispatcher) {
        var countingOut: CountingOutputStream? = null
        var bufferedOut: BufferedOutputStream? = null
        var bufferedPcmBytes = 0L
        var streamOpened = false
        try {
            outputFile.parentFile?.mkdirs()
            val rawOut = outputStreamFactory(outputFile)
            val counting = CountingOutputStream(rawOut)
            countingOut = counting
            val buffered = BufferedOutputStream(counting, streamBufferSizeBytes)
            bufferedOut = buffered
            streamOpened = true

            // Pre-reserve 44 bytes for the RIFF WAVE header
            buffered.write(ByteArray(WAV_HEADER_BYTES))

            for (chunk in channel) {
                if (chunk.isEmpty()) continue
                val remainingBytes = (maxPcmBytes - bufferedPcmBytes) and -2L
                if (remainingBytes <= 0L) continue
                val toWrite = minOf(chunk.size.toLong(), remainingBytes).toInt() and -2
                if (toWrite <= 0) continue
                buffered.write(chunk, 0, toWrite)
                bufferedPcmBytes += toWrite.toLong()
            }

            buffered.flush()
        } catch (e: IOException) {
            failureRef.compareAndSet(null, e)
            channel.close(e)
            channel.cancel(CancellationException("WAV writer I/O failure: ${e.message}", e))
        } catch (ce: CancellationException) {
            channel.close(ce)
            throw ce
        } catch (t: Throwable) {
            val wrapped = IOException("WAV writer failure: ${t.message}", t)
            failureRef.compareAndSet(null, wrapped)
            channel.close(t)
            channel.cancel(CancellationException("WAV writer failure: ${t.message}", t))
            if (t is Error) throw t
        } finally {
            channel.close(failureRef.get())
            if (bufferedOut != null) {
                if (failureRef.get() == null) {
                    try {
                        bufferedOut.flush()
                    } catch (e: IOException) {
                        failureRef.compareAndSet(null, e)
                    }
                }
                try {
                    bufferedOut.close()
                } catch (e: IOException) {
                    failureRef.compareAndSet(null, e)
                }
            }
            val actualFlushedPcmBytes = countingOut
                ?.let { (it.bytesWritten - WAV_HEADER_BYTES.toLong()).coerceAtLeast(0L) }
                ?.coerceAtMost(maxPcmBytes)
                ?: 0L
            writtenPcmBytesAtomic.set(actualFlushedPcmBytes)

            if (streamOpened) {
                try {
                    headerPatcher(outputFile, actualFlushedPcmBytes, sampleRate)
                } catch (e: IOException) {
                    failureRef.compareAndSet(null, e)
                }
            }
        }
    }

    suspend fun enqueue(pcmBytes: ByteArray) {
        failureRef.get()?.let { throw it }
        if (pcmBytes.isEmpty()) return
        try {
            channel.send(pcmBytes)
        } catch (e: Exception) {
            failureRef.get()?.let { throw it }
            throw e
        }
    }

    suspend fun closeAndAwait(): Long {
        if (closed.compareAndSet(false, true)) {
            channel.close()
        }
        withContext(NonCancellable) {
            writerJob.join()
        }
        return writtenPcmBytesAtomic.get()
    }

    companion object {
        const val WAV_HEADER_BYTES = 44
        const val DEFAULT_CHANNEL_CAPACITY = 64
        const val DEFAULT_STREAM_BUFFER_BYTES = 64 * 1024
        const val MAX_RIFF_PCM_BYTES = 0xFFFF_FFD0L
    }
}

class AudioRecorder {
    private val tag = "AudioRecorder"

    companion object {
        // Maximum PCM payload bytes that still keep RIFF chunkSize (36 + pcmBytes) within unsigned 32-bit range
        private const val MAX_RIFF_PCM_BYTES = 0xFFFF_FFD0L
        private const val STANDBY_STATE_RUNNING = 0
        private const val STANDBY_STATE_HANDED_OFF = 1
        private const val STANDBY_STATE_RELEASED = 2
    }

    private val configLock = Any()
    @Volatile
    private var configuredSampleRate = 44100
    @Volatile
    private var configuredSourceStrategy = "VOICE_RECOGNITION" // "UNPROCESSED", "VOICE_RECOGNITION", "MIC"
    @Volatile
    private var configuredPreRollEnabled = true

    @Volatile
    private var sampleRate = 44100
    @Volatile
    private var audioSourceStrategy = "VOICE_RECOGNITION" // "UNPROCESSED", "VOICE_RECOGNITION", "MIC"
    @Volatile
    private var preRollEnabled = true

    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT
    private var bufferSize = 0

    // Serializes hardware start/stop/standby transitions so overlapping rapid taps never corrupt AudioRecord
    private val lifecycleMutex = Mutex()
    private val captureTokenGenerator = AtomicLong(0L)
    @Volatile
    private var activeCaptureToken = 0L
    @Volatile
    private var activeHardwareToken = 0L

    private var audioRecord: AudioRecord? = null
    private var activeWriterJob: Job? = null
    private val coroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val released = AtomicBoolean(false)

    // State Flows for UI monitoring
    private val _isRecording = MutableStateFlow(false)
    val isRecording = _isRecording.asStateFlow()

    private val _currentRms = MutableStateFlow(0f)
    val currentRms = _currentRms.asStateFlow()

    private val _currentDbfs = MutableStateFlow(-60f)
    val currentDbfs = _currentDbfs.asStateFlow()

    private val _peakAmplitude = MutableStateFlow(0)
    val peakAmplitude = _peakAmplitude.asStateFlow()

    private val _elapsedMs = MutableStateFlow(0L)
    val elapsedMs = _elapsedMs.asStateFlow()

    private val _activeSourceLabel = MutableStateFlow(S.soundCheck.audioSourceHdOriginal)
    val activeSourceLabel = _activeSourceLabel.asStateFlow()

    private val _isClipping = MutableStateFlow(false)
    val isClipping = _isClipping.asStateFlow()

    private val _isTooQuiet = MutableStateFlow(false)
    val isTooQuiet = _isTooQuiet.asStateFlow()

    // Real-time flowing buffer for visualizer waveform points (normalized 0.02f..1.0f)
    private val _waveformPoints = MutableStateFlow<List<Float>>(emptyList())
    val waveformPoints = _waveformPoints.asStateFlow()

    // Auto-next silence progress state (0f..1f)
    private val _silenceProgress = MutableStateFlow(0f)
    val silenceProgress = _silenceProgress.asStateFlow()

    @Volatile
    private var lowVolumeThreshold = 250f
    @Volatile
    private var totalRecordedBytes = 0L
    @Volatile
    private var sessionMaxPeak = 0
    @Volatile
    private var activeOutputFile: File? = null
    @Volatile
    private var activeSessionSampleRate = 44100

    // Isolated Standby Pre-Roll Buffer (~110ms max, gated on post-stop cooldown & ambient silence)
    private val preRollGate = PreRollIsolationGate()
    private val standbyStateLock = Any()
    private val standbyTokenGenerator = AtomicLong(0L)
    @Volatile
    private var activeStandbyToken = 0L
    @Volatile
    private var standbyDesired = false
    @Volatile
    private var standbyHandoffRequested = false
    private var standbyJob: Job? = null
    private var standbyAudioRecord: AudioRecord? = null
    private var standbyOwnershipState: AtomicInteger? = null
    @Volatile
    private var standbyLabel: String = S.soundCheck.audioSourceHdOriginal

    // Optional real-time PCM callback for low-latency wireless ear-monitoring & dBFS telemetry
    @Volatile
    var onLivePcmFrame: ((samples: ShortArray, count: Int, sampleRate: Int, dbfs: Float, isClipping: Boolean) -> Unit)? = null

    fun setLowVolumeThreshold(thresh: Float) {
        lowVolumeThreshold = thresh
    }

    /**
     * Immediately flips UI recording state off and invalidates the specified capture token
     * when the user explicitly switches words while recording, preventing any cross-word hangover.
     */
    fun markStoppingImmediate(expectedToken: Long = 0L) {
        val cur = activeCaptureToken
        if (expectedToken == 0L || cur == expectedToken) {
            activeCaptureToken = 0L
            _isRecording.value = false
            _silenceProgress.value = 0f
        }
    }

    fun configureHardware(
        targetSampleRate: Int,
        sourceStrategy: String,
        enablePreRoll: Boolean
    ) {
        if (released.get()) return
        val normalizedRate = if (targetSampleRate in listOf(22050, 44100, 48000)) targetSampleRate else 44100
        synchronized(configLock) {
            configuredSampleRate = normalizedRate
            configuredSourceStrategy = sourceStrategy
            configuredPreRollEnabled = enablePreRoll
        }
        coroutineScope.launch {
            lifecycleMutex.withLock {
                if (released.get()) return@withLock
                val targetRate: Int
                val targetStrategy: String
                val targetPreRoll: Boolean
                synchronized(configLock) {
                    targetRate = configuredSampleRate
                    targetStrategy = configuredSourceStrategy
                    targetPreRoll = configuredPreRollEnabled
                }
                // Never mutate active session parameters while a recording or writer is in flight
                if (_isRecording.value || activeCaptureToken != 0L || activeWriterJob != null) {
                    return@withLock
                }
                val changed = sampleRate != targetRate ||
                    audioSourceStrategy != targetStrategy ||
                    preRollEnabled != targetPreRoll
                sampleRate = targetRate
                audioSourceStrategy = targetStrategy
                preRollEnabled = targetPreRoll
                if (!targetPreRoll) {
                    stopStandbyLoopLocked()
                } else if (changed && standbyDesired) {
                    stopStandbyLoopLocked()
                    startStandbyLoopLocked()
                }
            }
        }
    }

    private fun syncConfiguredHardwareLocked() {
        val targetRate: Int
        val targetStrategy: String
        val targetPreRoll: Boolean
        synchronized(configLock) {
            targetRate = configuredSampleRate
            targetStrategy = configuredSourceStrategy
            targetPreRoll = configuredPreRollEnabled
        }
        sampleRate = targetRate
        audioSourceStrategy = targetStrategy
        preRollEnabled = targetPreRoll
    }

    /**
     * Enables or disables lightweight live standby pre-roll buffering (~110ms) when the user is
     * actively on a recording screen and [preRollEnabled] is true, eliminating hardware cold-start
     * plosive/sibilant loss without ever bleeding previous-word audio into the next word.
     */
    fun setStandbyPreRollActive(active: Boolean) {
        if (released.get()) {
            standbyDesired = false
            return
        }
        standbyDesired = active
        coroutineScope.launch {
            lifecycleMutex.withLock {
                syncConfiguredHardwareLocked()
                if (released.get() || !standbyDesired || !preRollEnabled) {
                    stopStandbyLoopLocked()
                } else if (!_isRecording.value && activeCaptureToken == 0L && activeWriterJob == null) {
                    startStandbyLoopLocked()
                }
            }
        }
    }

    private fun quietCeilingForStandby(): Float = maxOf(lowVolumeThreshold * 1.35f, 420f)

    private fun startStandbyLoopLocked() {
        if (released.get() || !standbyDesired || !preRollEnabled || _isRecording.value || activeCaptureToken != 0L || activeWriterJob != null) return
        if (standbyJob?.isActive == true) return
        val myStandbyToken = standbyTokenGenerator.incrementAndGet()
        val requestedRate = sampleRate
        val ownershipState = AtomicInteger(STANDBY_STATE_RUNNING)
        synchronized(standbyStateLock) {
            activeStandbyToken = myStandbyToken
            standbyHandoffRequested = false
            standbyOwnershipState = ownershipState
        }
        preRollGate.resetForFreshStandby(System.currentTimeMillis())

        standbyJob = coroutineScope.launch {
            var rec: AudioRecord? = null
            try {
                val (created, label) = createAndStartAudioRecord()
                if (created == null || created.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    try { created?.release() } catch (_: Exception) {}
                    return@launch
                }
                val accepted = synchronized(standbyStateLock) {
                    val stillValid = isActive &&
                        !released.get() &&
                        !standbyHandoffRequested &&
                        activeStandbyToken == myStandbyToken &&
                        standbyDesired &&
                        preRollEnabled &&
                        !_isRecording.value &&
                        activeCaptureToken == 0L
                    if (stillValid) {
                        rec = created
                        standbyAudioRecord = created
                        standbyLabel = label
                        true
                    } else {
                        false
                    }
                }
                if (!accepted) {
                    try { created.stop() } catch (_: Exception) {}
                    try { created.release() } catch (_: Exception) {}
                    return@launch
                }

                val standbySampleRate = created.sampleRate.takeIf { it in 8000..192000 } ?: requestedRate
                val buf = ShortArray(512) // ~11.6ms at 44.1kHz for fine-grained pre-roll & fast handoff
                while (isActive &&
                    standbyDesired &&
                    preRollEnabled &&
                    !standbyHandoffRequested &&
                    activeStandbyToken == myStandbyToken &&
                    ownershipState.get() == STANDBY_STATE_RUNNING
                ) {
                    val activeStandby = synchronized(standbyStateLock) { standbyAudioRecord } ?: break
                    val n = activeStandby.read(buf, 0, buf.size)
                    if (n > 0) {
                        preRollGate.offerStandbyChunk(
                            samples = buf,
                            count = n,
                            sampleRate = standbySampleRate,
                            nowMs = System.currentTimeMillis(),
                            quietRmsCeiling = quietCeilingForStandby()
                        )
                    } else if (n < 0) {
                        break
                    } else {
                        delay(4)
                    }
                }
            } catch (_: CancellationException) {
                // Normal handoff to active recording or screen exit
            } catch (e: Exception) {
                Log.w(tag, "Standby pre-roll stopped: ${e.message}")
            } finally {
                val currentStandby = rec
                if (currentStandby != null) {
                    synchronized(standbyStateLock) {
                        if (standbyAudioRecord === currentStandby) {
                            standbyAudioRecord = null
                        }
                        if (standbyOwnershipState === ownershipState) {
                            standbyOwnershipState = null
                        }
                        if (activeStandbyToken == myStandbyToken) {
                            activeStandbyToken = 0L
                        }
                    }
                    // Only release here if ownership was NOT handed off to active capture
                    if (ownershipState.compareAndSet(STANDBY_STATE_RUNNING, STANDBY_STATE_RELEASED)) {
                        try { currentStandby.stop() } catch (_: Exception) {}
                        try { currentStandby.release() } catch (_: Exception) {}
                    }
                }
            }
        }
    }

    private suspend fun stopStandbyLoopLocked() {
        val job = standbyJob
        standbyJob = null
        val rec: AudioRecord?
        synchronized(standbyStateLock) {
            standbyHandoffRequested = true
            activeStandbyToken = 0L
            rec = standbyAudioRecord
            standbyAudioRecord = null
        }
        preRollGate.clear()
        job?.cancel()
        if (rec != null && rec !== audioRecord) {
            try {
                rec.stop()
            } catch (_: Exception) {}
        }
        try {
            withTimeoutOrNull(300L) {
                job?.join()
            }
        } catch (_: Exception) {}
        // Never release rec concurrently if standbyJob timed out; standbyJob's finally owns release().
    }

    /**
     * Drains any unread PCM samples sitting in the OS/JavaSound kernel buffer at the moment of handoff
     * so no stale backlog can accumulate beyond the isolated 110ms pre-roll window.
     */
    private fun drainHardwareBacklogIntoGate(rec: AudioRecord, currentRate: Int) {
        val drainBuf = ShortArray(512)
        var safetyLoops = 0
        val nowMs = System.currentTimeMillis()
        val ceiling = quietCeilingForStandby()
        while (safetyLoops < 32) {
            safetyLoops++
            val readCount = try {
                rec.read(drainBuf, 0, drainBuf.size, AudioRecord.READ_NON_BLOCKING)
            } catch (_: Exception) {
                0
            }
            if (readCount <= 0) break
            preRollGate.offerStandbyChunk(
                samples = drainBuf,
                count = readCount,
                sampleRate = currentRate,
                nowMs = nowMs,
                quietRmsCeiling = ceiling
            )
        }
    }

    init {
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        bufferSize = if (minBuf > 0) maxOf(minBuf * 2, 4096) else 8192
    }

    /**
     * Initializes and starts an AudioRecord instance, verifying that it actually enters
     * RECORDSTATE_RECORDING. Prioritizes the user's selected audio source strategy,
     * then falls back gracefully.
     */
    @SuppressLint("MissingPermission")
    private fun createAndStartAudioRecord(): Pair<AudioRecord?, String> {
        val candidates = when (audioSourceStrategy) {
            "UNPROCESSED" -> listOf(
                MediaRecorder.AudioSource.UNPROCESSED to S.soundCheck.audioSourceUnprocessed,
                MediaRecorder.AudioSource.VOICE_RECOGNITION to S.soundCheck.audioSourceVoiceClean,
                MediaRecorder.AudioSource.MIC to S.soundCheck.audioSourceMic,
                MediaRecorder.AudioSource.DEFAULT to S.soundCheck.audioSourceDefault
            )
            "MIC" -> listOf(
                MediaRecorder.AudioSource.MIC to S.soundCheck.audioSourceMic,
                MediaRecorder.AudioSource.VOICE_RECOGNITION to S.soundCheck.audioSourceVoiceClean,
                MediaRecorder.AudioSource.DEFAULT to S.soundCheck.audioSourceDefault
            )
            else -> listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION to S.soundCheck.audioSourceVoiceClean,
                MediaRecorder.AudioSource.MIC to S.soundCheck.audioSourceMic,
                MediaRecorder.AudioSource.DEFAULT to S.soundCheck.audioSourceDefault
            )
        }

        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        val safeBufferSize = if (minBuf > 0) maxOf(minBuf * 2, 4096) else 8192
        bufferSize = safeBufferSize

        for ((source, label) in candidates) {
            var rec: AudioRecord? = null
            try {
                rec = AudioRecord(
                    source,
                    sampleRate,
                    channelConfig,
                    audioFormat,
                    safeBufferSize
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    rec.startRecording()
                    if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        return rec to label
                    }
                }
                rec.release()
            } catch (e: Exception) {
                Log.w(tag, "AudioSource $label failed to start: ${e.message}")
                try {
                    rec?.release()
                } catch (ignored: Exception) {}
            }
        }
        return null to S.soundCheck.micNotReady
    }

    private suspend fun stopAndAwaitWriterLocked(timeoutMs: Long): Boolean {
        val writer = activeWriterJob
        activeWriterJob = null
        activeHardwareToken = 0L
        val rec = audioRecord
        audioRecord = null

        try {
            rec?.stop()
        } catch (_: Exception) {}

        val finished = if (writer != null) {
            try {
                withTimeoutOrNull(timeoutMs) {
                    writer.join()
                    true
                } ?: false
            } catch (_: Exception) {
                false
            }
        } else {
            // Only release directly if no writer coroutine owns this AudioRecord
            try {
                rec?.release()
            } catch (_: Exception) {}
            true
        }
        return finished
    }

    @SuppressLint("MissingPermission")
    fun startRecording(
        outputFile: File,
        autoNextEnabled: Boolean,
        vadThreshold: Float,
        silenceDurationMs: Long,
        onAutoNextTriggered: () -> Unit
    ): Long {
        if (released.get()) return 0L
        val existingToken = activeCaptureToken
        if (_isRecording.value && existingToken != 0L) return existingToken

        val myToken = captureTokenGenerator.incrementAndGet()
        activeCaptureToken = myToken
        _isRecording.value = true
        _silenceProgress.value = 0f
        _elapsedMs.value = 0L
        _currentDbfs.value = -60f
        _isClipping.value = false
        _isTooQuiet.value = false
        _waveformPoints.value = emptyList()

        coroutineScope.launch {
            lifecycleMutex.withLock {
                // Ensure any leftover writer from a just-ended previous session is stopped & awaited first
                if (activeWriterJob != null || audioRecord != null) {
                    stopAndAwaitWriterLocked(1200L)
                    preRollGate.onRecordingStopped(System.currentTimeMillis())
                }

                syncConfiguredHardwareLocked()

                // If user already tapped Stop or switched words while waiting on previous teardown, abort cleanly
                if (released.get() || activeCaptureToken != myToken || !_isRecording.value) {
                    stopStandbyLoopLocked()
                    if (!released.get() && standbyDesired && preRollEnabled && !_isRecording.value && activeCaptureToken == 0L) {
                        startStandbyLoopLocked()
                    }
                    return@withLock
                }

                totalRecordedBytes = 0L
                sessionMaxPeak = 0
                activeOutputFile = outputFile

                // Coordinate zero-bleed handoff from live standby AudioRecord
                val prevStandbyJob = standbyJob
                standbyJob = null
                val handedOffStandby: AudioRecord?
                val handedOffState: AtomicInteger?
                synchronized(standbyStateLock) {
                    standbyHandoffRequested = true
                    activeStandbyToken = 0L
                    handedOffStandby = standbyAudioRecord
                    handedOffState = standbyOwnershipState
                    standbyAudioRecord = null
                    standbyOwnershipState = null
                }

                val canTryAdopt = preRollEnabled &&
                    handedOffStandby != null &&
                    handedOffState != null &&
                    handedOffStandby.state == AudioRecord.STATE_INITIALIZED &&
                    handedOffStandby.recordingState == AudioRecord.RECORDSTATE_RECORDING
                var adopted = canTryAdopt &&
                    handedOffState!!.compareAndSet(STANDBY_STATE_RUNNING, STANDBY_STATE_HANDED_OFF)

                if (!adopted) {
                    try {
                        handedOffStandby?.stop()
                    } catch (_: Exception) {}
                }

                try {
                    withTimeoutOrNull(300L) {
                        prevStandbyJob?.cancelAndJoin()
                    }
                } catch (_: Exception) {}

                val standbyFinished = prevStandbyJob == null || prevStandbyJob.isCompleted
                if (adopted && !standbyFinished && handedOffStandby != null && handedOffState != null) {
                    // Standby read loop timed out; never share AudioRecord across two readers
                    try {
                        handedOffStandby.stop()
                    } catch (_: Exception) {}
                    handedOffState.compareAndSet(STANDBY_STATE_HANDED_OFF, STANDBY_STATE_RUNNING)
                    if (prevStandbyJob != null && prevStandbyJob.isCompleted &&
                        handedOffState.compareAndSet(STANDBY_STATE_RUNNING, STANDBY_STATE_RELEASED)
                    ) {
                        try {
                            handedOffStandby.release()
                        } catch (_: Exception) {}
                    }
                    adopted = false
                }

                var activeRec: AudioRecord? = null
                var livePreRollChunks: List<ShortArray> = emptyList()
                if (adopted && handedOffStandby != null) {
                    val handoffRate = handedOffStandby.sampleRate.takeIf { it in 8000..192000 } ?: sampleRate
                    if (handoffRate == sampleRate &&
                        handedOffStandby.state == AudioRecord.STATE_INITIALIZED &&
                        handedOffStandby.recordingState == AudioRecord.RECORDSTATE_RECORDING
                    ) {
                        activeRec = handedOffStandby
                        _activeSourceLabel.value = standbyLabel
                        drainHardwareBacklogIntoGate(handedOffStandby, handoffRate)
                        livePreRollChunks = preRollGate.consumeForRecordingStart(handoffRate)
                    } else {
                        try {
                            handedOffStandby.stop()
                            handedOffStandby.release()
                        } catch (_: Exception) {}
                        preRollGate.clear()
                    }
                } else {
                    preRollGate.clear()
                }

                if (activeRec == null) {
                    if (released.get() || activeCaptureToken != myToken || !_isRecording.value) {
                        if (!released.get() && standbyDesired && preRollEnabled && !_isRecording.value && activeCaptureToken == 0L) {
                            startStandbyLoopLocked()
                        }
                        return@withLock
                    }
                    val (freshRec, label) = createAndStartAudioRecord()
                    activeRec = freshRec
                    _activeSourceLabel.value = label
                    livePreRollChunks = emptyList()
                }

                if (activeRec == null ||
                    activeRec.state != AudioRecord.STATE_INITIALIZED ||
                    activeRec.recordingState != AudioRecord.RECORDSTATE_RECORDING
                ) {
                    Log.e(tag, "AudioRecord initialization or startRecording failed.")
                    try { activeRec?.release() } catch (_: Exception) {}
                    audioRecord = null
                    activeHardwareToken = 0L
                    if (activeCaptureToken == myToken) {
                        activeCaptureToken = 0L
                        _isRecording.value = false
                    }
                    return@withLock
                }

                // Re-verify capture token AFTER potentially slow hardware open before writing any file
                if (released.get() || activeCaptureToken != myToken || !_isRecording.value) {
                    try { activeRec.stop() } catch (_: Exception) {}
                    try { activeRec.release() } catch (_: Exception) {}
                    audioRecord = null
                    activeHardwareToken = 0L
                    preRollGate.clear()
                    if (!released.get() && standbyDesired && preRollEnabled && !_isRecording.value && activeCaptureToken == 0L) {
                        startStandbyLoopLocked()
                    }
                    return@withLock
                }

                val sessionSampleRate = activeRec.sampleRate.takeIf { it in 8000..192000 } ?: sampleRate
                activeSessionSampleRate = sessionSampleRate
                audioRecord = activeRec
                activeHardwareToken = myToken
                activeWriterJob = coroutineScope.launch(Dispatchers.IO) {
                    writePcmAndMonitor(
                        sessionToken = myToken,
                        rec = activeRec,
                        sessionSampleRate = sessionSampleRate,
                        outputFile = outputFile,
                        livePreRollChunks = livePreRollChunks,
                        autoNextEnabled = autoNextEnabled,
                        vadThreshold = vadThreshold,
                        silenceDurationMs = silenceDurationMs,
                        onAutoNextTriggered = onAutoNextTriggered
                    )
                }
            }
        }
        return myToken
    }

    private suspend fun writePcmAndMonitor(
        sessionToken: Long,
        rec: AudioRecord,
        sessionSampleRate: Int,
        outputFile: File,
        livePreRollChunks: List<ShortArray>,
        autoNextEnabled: Boolean,
        vadThreshold: Float,
        silenceDurationMs: Long,
        onAutoNextTriggered: () -> Unit
    ) {
        var wavWriter: BufferedAsyncWavWriter? = null
        var totalBytesEnqueued = 0L
        try {
            // Re-verify capture token before deleting or overwriting destination file
            if (!currentCoroutineContext().isActive ||
                released.get() ||
                activeCaptureToken != sessionToken ||
                !_isRecording.value
            ) {
                return
            }

            if (outputFile.exists()) {
                outputFile.delete()
            }
            outputFile.parentFile?.mkdirs()
            val writer = BufferedAsyncWavWriter(
                outputFile = outputFile,
                sampleRate = sessionSampleRate,
                scope = CoroutineScope(currentCoroutineContext())
            )
            wavWriter = writer

            val readChunkShorts = 1024 // ~23.2ms per frame at 44.1kHz
            val shortBuffer = ShortArray(readChunkShorts)

            var isFirstWrittenChunk = true
            if (livePreRollChunks.isNotEmpty()) {
                for (chunk in livePreRollChunks) {
                    if (chunk.isEmpty() || totalBytesEnqueued >= MAX_RIFF_PCM_BYTES) continue
                    val work = if (isFirstWrittenChunk) {
                        isFirstWrittenChunk = false
                        chunk.copyOf().also { arr ->
                            val fadeLen = minOf(48, arr.size)
                            for (i in 0 until fadeLen) {
                                arr[i] = ((arr[i].toInt() * i) / fadeLen).toShort()
                            }
                        }
                    } else {
                        chunk
                    }
                    var chunkPeak = 0
                    for (s in work) {
                        val a = abs(s.toInt())
                        if (a > chunkPeak) chunkPeak = a
                    }
                    if (chunkPeak > sessionMaxPeak) sessionMaxPeak = chunkPeak

                    var offset = 0
                    while (offset < work.size && totalBytesEnqueued < MAX_RIFF_PCM_BYTES) {
                        val n = minOf(readChunkShorts, work.size - offset)
                        val remainingBytes = (MAX_RIFF_PCM_BYTES - totalBytesEnqueued) and -2L
                        val writeBytes = minOf(n * 2L, remainingBytes).toInt()
                        if (writeBytes <= 0) break
                        val writeShorts = writeBytes / 2
                        writer.enqueue(shortsToLittleEndianBytes(work, offset, writeShorts))
                        totalBytesEnqueued += writeBytes.toLong()
                        offset += writeShorts
                    }
                }
                totalRecordedBytes = totalBytesEnqueued
            }

            val vadTracker = SpeechTurnVadTracker(
                vadThreshold = vadThreshold,
                lowVolumeThreshold = lowVolumeThreshold,
                silenceDurationMs = silenceDurationMs
            )
            val visualPoints = ArrayDeque<Float>(56)
            var consecutiveErrors = 0
            var lastUiEmitMs = 0L

            while (currentCoroutineContext().isActive &&
                activeCaptureToken == sessionToken &&
                _isRecording.value &&
                totalBytesEnqueued < MAX_RIFF_PCM_BYTES
            ) {
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    break
                }

                val readResult = rec.read(shortBuffer, 0, shortBuffer.size)
                if (readResult < 0) {
                    consecutiveErrors++
                    Log.w(tag, "AudioRecord.read returned error code: $readResult")
                    if (consecutiveErrors > 10) break
                    delay(10)
                    continue
                }
                if (readResult == 0) {
                    delay(5)
                    continue
                }
                consecutiveErrors = 0

                // Micro 32-sample (~0.7ms) click-prevention ramp on very first hardware chunk when cold-started
                if (isFirstWrittenChunk) {
                    isFirstWrittenChunk = false
                    val fadeLen = minOf(32, readResult)
                    for (i in 0 until fadeLen) {
                        shortBuffer[i] = ((shortBuffer[i].toInt() * i) / fadeLen).toShort()
                    }
                }

                val remainingBytes = (MAX_RIFF_PCM_BYTES - totalBytesEnqueued) and -2L
                val writeBytes = minOf(readResult * 2L, remainingBytes).toInt()
                if (writeBytes <= 0) break
                val writeShorts = writeBytes / 2

                val nowMs = System.currentTimeMillis()
                var sumSquares = 0.0
                var currentBlockMax = 0
                for (i in 0 until writeShorts) {
                    val sample = shortBuffer[i].toInt()
                    val absSample = abs(sample)
                    if (absSample > currentBlockMax) {
                        currentBlockMax = absSample
                    }
                    sumSquares += sample.toDouble() * sample.toDouble()
                }

                val rms = sqrt(sumSquares / writeShorts).toFloat()
                _currentRms.value = rms
                _peakAmplitude.value = currentBlockMax
                if (currentBlockMax > sessionMaxPeak) {
                    sessionMaxPeak = currentBlockMax
                }

                val peakNorm = (currentBlockMax / 26000f).coerceIn(0.03f, 1f)
                val rmsNorm = (rms / 10000f).coerceIn(0.03f, 1f)
                val normalizedPoint = maxOf(peakNorm * 0.7f, rmsNorm)
                visualPoints.addLast(normalizedPoint)
                if (visualPoints.size > 48) {
                    visualPoints.removeFirst()
                }

                writer.enqueue(shortsToLittleEndianBytes(shortBuffer, 0, writeShorts))
                totalBytesEnqueued += writeBytes.toLong()
                totalRecordedBytes = totalBytesEnqueued

                val normRms = (rms / 32768f).coerceAtLeast(1e-5f)
                val frameDbfs = (20.0 * log10(normRms.toDouble())).toFloat().coerceIn(-60f, 0f)
                val frameClip = currentBlockMax > 30500
                val shouldEmitUi = (nowMs - lastUiEmitMs) >= 38L || frameClip
                if (shouldEmitUi) {
                    lastUiEmitMs = nowMs
                    _currentDbfs.value = frameDbfs
                    _isClipping.value = frameClip
                    _isTooQuiet.value = rms < lowVolumeThreshold
                    _waveformPoints.value = visualPoints.toList()
                    _elapsedMs.value = (totalBytesEnqueued * 1000L) / (sessionSampleRate * 2L)
                }

                onLivePcmFrame?.let { cb ->
                    try {
                        cb(shortBuffer, writeShorts, sessionSampleRate, frameDbfs, frameClip)
                    } catch (_: Exception) {}
                }

                // Voice Activity Detection & Auto-Next with dual-threshold hysteresis
                if (autoNextEnabled) {
                    val frameMs = ((writeShorts * 1000L) / sessionSampleRate.coerceAtLeast(8000)).coerceAtLeast(10L)
                    val reachedEndSilence = vadTracker.step(rms = rms, frameDurationMs = frameMs, nowMs = nowMs)
                    val progress = vadTracker.silenceProgress
                    if (shouldEmitUi || progress >= 1f || progress == 0f) {
                        _silenceProgress.value = progress
                    }
                    if (reachedEndSilence) {
                        Log.d(tag, "Silence threshold reached. Triggering automatic advance.")
                        withContext(Dispatchers.Main) {
                            onAutoNextTriggered()
                        }
                        break
                    }
                } else if (_silenceProgress.value != 0f) {
                    _silenceProgress.value = 0f
                }
            }

            // Close the writer channel and await final flush & RIFF WAVE header patching
            totalRecordedBytes = writer.closeAndAwait()
            writer.failure?.let { ioErr ->
                Log.e(tag, "WAV async writer encountered disk I/O error: ${ioErr.message}", ioErr)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(tag, "Recording background thread loop crashed: ${e.message}", e)
        } finally {
            val writer = wavWriter
            if (writer != null) {
                try {
                    withContext(NonCancellable) {
                        totalRecordedBytes = writer.closeAndAwait()
                    }
                    writer.failure?.let { ioErr ->
                        Log.e(tag, "Failed to finalize WAV output cleanly: ${ioErr.message}", ioErr)
                    }
                } catch (e: Exception) {
                    Log.e(tag, "Failed to finalize WAV header: ${e.message}", e)
                }
            }
            // Read-loop coroutine exclusively owns AudioRecord.release() so native read() never races release()
            try {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            } catch (_: Exception) {}
            try {
                rec.release()
            } catch (_: Exception) {}
        }
    }

    /**
     * Stops active recording and evaluates acoustic quality directly on the flushed WAV file.
     *
     * @param tailHangoverMs Optional post-release capture cushion (default `115ms` for manual/hold stops)
     *        so releasing the button right as the speaker finishes a nasal coda or falling tone never clips the tail.
     *        Pass `0L` when stopping via VAD silence timeout, word switch, or lifecycle teardown.
     */
    suspend fun stopRecording(
        tailHangoverMs: Long = 115L,
        expectedToken: Long = 0L,
        expectedOutputFile: File? = null
    ): RecordingQualityInfo {
        val targetToken = if (expectedToken != 0L) expectedToken else activeCaptureToken
        if (!_isRecording.value && targetToken == 0L && activeWriterJob == null && expectedOutputFile == null) {
            return RecordingQualityInfo("未录制", 0, 0f, 0)
        }

        if (_isRecording.value && targetToken != 0L && activeCaptureToken == targetToken && tailHangoverMs > 0L) {
            delay(tailHangoverMs.coerceIn(0L, 260L))
        }

        // Clear global recording state only if it still belongs to the session we are stopping
        if (targetToken != 0L && activeCaptureToken == targetToken) {
            activeCaptureToken = 0L
            _isRecording.value = false
            _silenceProgress.value = 0f
        } else if (expectedToken == 0L && activeCaptureToken == 0L) {
            _isRecording.value = false
            _silenceProgress.value = 0f
        }

        var capturedOutFile: File? = expectedOutputFile
        var capturedPeak = 0
        var capturedBytes = 0L
        var capturedRate = activeSessionSampleRate
        var writerFinished = true

        lifecycleMutex.withLock {
            val shouldStopCurrentHardware = when {
                targetToken != 0L -> activeHardwareToken == targetToken
                else -> activeCaptureToken == 0L && activeWriterJob != null
            }

            if (shouldStopCurrentHardware) {
                writerFinished = stopAndAwaitWriterLocked(1500L)

                if (capturedOutFile == null) {
                    capturedOutFile = activeOutputFile
                }
                capturedPeak = sessionMaxPeak.coerceAtLeast(_peakAmplitude.value)
                capturedBytes = totalRecordedBytes
                capturedRate = activeSessionSampleRate

                syncConfiguredHardwareLocked()

                // Mark stop timestamp & require post-stop cooldown + ambient silence before pre-roll buffers again
                preRollGate.onRecordingStopped(System.currentTimeMillis())

                if (!released.get() && standbyDesired && preRollEnabled && !_isRecording.value && activeCaptureToken == 0L) {
                    startStandbyLoopLocked()
                }
            }
        }

        val finalFile = capturedOutFile
        if (writerFinished && finalFile != null && finalFile.exists() && finalFile.length() > 44L) {
            val report = SpeechQualityEvaluator.evaluate(
                wavFile = finalFile,
                lowVolumeRmsThreshold = lowVolumeThreshold
            )
            return RecordingQualityInfo(
                status = report.primaryStatus,
                peakAmplitude = report.peakAmplitude.coerceAtLeast(capturedPeak),
                avgRms = report.avgSpeechRms,
                durationMs = report.totalDurationMs
            )
        }

        val duration = ((capturedBytes * 1000L) / (capturedRate.coerceAtLeast(8000) * 2L)).toInt()
        return RecordingQualityInfo(
            status = if (duration < 240) "极短/空音" else "音量过低",
            peakAmplitude = capturedPeak,
            avgRms = 0f,
            durationMs = duration
        )
    }

    /**
     * Permanently releases hardware AudioRecord instances (both active capture and standby pre-roll)
     * using AudioRecorder's own internal scope (never relying on a caller's possibly-cancelled
     * ViewModel scope), waits for the WAV writer to finalize headers, and then cancels the internal scope.
     */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        standbyDesired = false
        synchronized(standbyStateLock) {
            standbyHandoffRequested = true
            activeStandbyToken = 0L
        }
        onLivePcmFrame = null
        activeCaptureToken = 0L
        _isRecording.value = false
        _silenceProgress.value = 0f

        coroutineScope.launch {
            try {
                lifecycleMutex.withLock {
                    stopStandbyLoopLocked()
                    stopAndAwaitWriterLocked(1500L)
                    preRollGate.onRecordingStopped(System.currentTimeMillis())
                }
            } catch (e: Exception) {
                if (e !is CancellationException) {
                    Log.w(tag, "AudioRecorder release cleanup error: ${e.message}")
                }
            } finally {
                coroutineScope.cancel()
            }
        }
    }

    private fun writeWavHeader(raf: RandomAccessFile, pcmDataLength: Long, wavSampleRate: Int) {
        writeWavHeaderToRaf(raf, pcmDataLength, wavSampleRate)
    }
}

data class RecordingQualityInfo(
    val status: String,
    val peakAmplitude: Int,
    val avgRms: Float,
    val durationMs: Int
)
