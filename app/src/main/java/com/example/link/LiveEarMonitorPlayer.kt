package com.example.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import com.example.audio.AcousticAlignPlatformBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Abstraction over the native 48 kHz streaming denoiser so [LiveEarMonitorPlayer]
 * can be unit-tested cleanly on JVM without requiring native `.so`/`.dll` binaries.
 */
internal interface EarMonitorDenoiserBridge {
    fun hasDenoiser(): Boolean
    fun createStream48k(): Long
    fun processFrame48k(handle: Long, frame480: FloatArray): FloatArray?
    fun destroyStream48k(handle: Long)
}

internal object PlatformEarMonitorDenoiserBridge : EarMonitorDenoiserBridge {
    override fun hasDenoiser(): Boolean = AcousticAlignPlatformBridge.hasDenoiser()
    override fun createStream48k(): Long = AcousticAlignPlatformBridge.createDenoiseStream48k()
    override fun processFrame48k(handle: Long, frame480: FloatArray): FloatArray? =
        AcousticAlignPlatformBridge.processDenoiseFrame48k(handle, frame480)
    override fun destroyStream48k(handle: Long) =
        AcousticAlignPlatformBridge.destroyDenoiseStream48k(handle)
}

/**
 * Bounded 16 kHz PCM ring buffer (default 64 ms = 1024 samples) that drops oldest samples
 * on overflow to prevent latency buildup in live wireless ear monitoring.
 */
internal class BoundedPcmRingBuffer(
    val capacitySamples: Int = LiveEarMonitorPlayer.RING_CAPACITY_SAMPLES_16K
) {
    init {
        require(capacitySamples >= LiveEarMonitorPlayer.FRAME_16K_SAMPLES) {
            "Ring buffer capacity ($capacitySamples) must be >= frame size (${LiveEarMonitorPlayer.FRAME_16K_SAMPLES})"
        }
    }

    private val buffer = ShortArray(capacitySamples)
    private val lock = Object()
    private var readPos = 0
    private var writePos = 0
    private var size = 0
    private var totalDroppedSamples = 0L

    fun available(): Int = synchronized(lock) { size }

    fun droppedSamples(): Long = synchronized(lock) { totalDroppedSamples }

    fun write(src: ShortArray, offset: Int = 0, length: Int = src.size): Int {
        if (length <= 0 || offset < 0 || offset + length > src.size) return 0
        synchronized(lock) {
            var dropped = 0
            if (length >= capacitySamples) {
                dropped = size + (length - capacitySamples)
                val keepStart = offset + (length - capacitySamples)
                System.arraycopy(src, keepStart, buffer, 0, capacitySamples)
                readPos = 0
                writePos = 0
                size = capacitySamples
            } else {
                val overflow = (size + length) - capacitySamples
                if (overflow > 0) {
                    readPos = (readPos + overflow) % capacitySamples
                    size -= overflow
                    dropped = overflow
                }
                val firstChunk = minOf(length, capacitySamples - writePos)
                System.arraycopy(src, offset, buffer, writePos, firstChunk)
                val secondChunk = length - firstChunk
                if (secondChunk > 0) {
                    System.arraycopy(src, offset + firstChunk, buffer, 0, secondChunk)
                }
                writePos = (writePos + length) % capacitySamples
                size += length
            }
            totalDroppedSamples += dropped.toLong()
            lock.notifyAll()
            return dropped
        }
    }

    fun readNonBlocking(dst: ShortArray, offset: Int = 0, count: Int = dst.size): Boolean {
        if (count <= 0 || offset < 0 || offset + count > dst.size) return false
        synchronized(lock) {
            if (size < count) return false
            copyOutLocked(dst, offset, count)
            return true
        }
    }

    fun readBlocking(
        dst: ShortArray,
        offset: Int = 0,
        count: Int = dst.size,
        shouldContinue: () -> Boolean
    ): Boolean {
        if (count <= 0 || offset < 0 || offset + count > dst.size) return false
        synchronized(lock) {
            while (size < count) {
                if (!shouldContinue()) return false
                try {
                    lock.wait()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            copyOutLocked(dst, offset, count)
            return true
        }
    }

    private fun copyOutLocked(dst: ShortArray, offset: Int, count: Int) {
        val firstChunk = minOf(count, capacitySamples - readPos)
        System.arraycopy(buffer, readPos, dst, offset, firstChunk)
        val secondChunk = count - firstChunk
        if (secondChunk > 0) {
            System.arraycopy(buffer, 0, dst, offset + firstChunk, secondChunk)
        }
        readPos = (readPos + count) % capacitySamples
        size -= count
    }

    fun clear() {
        synchronized(lock) {
            readPos = 0
            writePos = 0
            size = 0
            lock.notifyAll()
        }
    }

    fun wakeAll() {
        synchronized(lock) {
            lock.notifyAll()
        }
    }
}

/**
 * Pure-Kotlin 9-tap windowed-Sinc FIR resampler for integer-ratio 16 kHz ↔ 48 kHz (1:3 / 3:1)
 * streaming ear-monitor frames (160 samples @ 16 kHz ↔ 480 samples @ 48 kHz).
 *
 * Maintains causal overlap history across consecutive 10 ms frames so frame boundaries remain
 * click-free, and normalizes each filter branch to unity DC gain.
 */
internal class EarMonitorResampler3x {

    companion object {
        const val FRAME_16K = 160
        const val FRAME_48K = 480
        private const val INV_SHORT_SCALE = 1.0f / 32768.0f
        private const val SHORT_SCALE = 32768.0f
        private const val WINDOW_HALF_SPAN = 4.5

        private fun sinc(x: Double): Double =
            if (abs(x) < 1e-12) 1.0 else sin(PI * x) / (PI * x)

        private fun hamming(n: Double): Double =
            0.54 + 0.46 * cos(PI * n / WINDOW_HALF_SPAN)

        // 9-tap 3rd-band interpolation polyphase weights (wc = pi/3):
        // Phase 0 is exact [0, 1, 0]; Phase 1 uses offsets (+4/3, +1/3, -2/3); Phase 2 mirrors Phase 1.
        private val UP_P1_M1: Float
        private val UP_P1_0: Float
        private val UP_P1_P1: Float

        // 9-tap symmetric windowed-Sinc lowpass FIR for 3:1 anti-alias decimation (wc = 0.28*pi, ~6.72 kHz @ 48 kHz)
        private val DECIMATE_TAPS = FloatArray(9)

        init {
            val rawM1 = sinc(4.0 / 3.0) * hamming(4.0)
            val raw0 = sinc(1.0 / 3.0) * hamming(1.0)
            val rawP1 = sinc(-2.0 / 3.0) * hamming(-2.0)
            val sumUp = rawM1 + raw0 + rawP1
            UP_P1_M1 = (rawM1 / sumUp).toFloat()
            UP_P1_0 = (raw0 / sumUp).toFloat()
            UP_P1_P1 = (rawP1 / sumUp).toFloat()

            val rawDec = DoubleArray(9)
            var decSum = 0.0
            for (i in 0 until 9) {
                val n = (i - 4).toDouble()
                val v = 0.28 * sinc(0.28 * n) * hamming(n)
                rawDec[i] = v
                decSum += v
            }
            for (i in 0 until 9) {
                DECIMATE_TAPS[i] = (rawDec[i] / decSum).toFloat()
            }
        }
    }

    private val upHist = FloatArray(3)
    private var upPrimed = false

    private val downHist = FloatArray(8)
    private var downPrimed = false

    fun reset() {
        upHist.fill(0f)
        upPrimed = false
        downHist.fill(0f)
        downPrimed = false
    }

    /**
     * Upsamples 160 samples @ 16 kHz ([ShortArray]) into 480 normalized float samples @ 48 kHz (`[-1.0, 1.0]`).
     */
    fun upsample160To480(in16k: ShortArray, out48k: FloatArray) {
        require(in16k.size == FRAME_16K) { "Expected $FRAME_16K 16kHz samples, got ${in16k.size}" }
        require(out48k.size == FRAME_48K) { "Expected $FRAME_48K 48kHz samples, got ${out48k.size}" }
        if (!upPrimed) {
            upHist.fill(in16k[0].toFloat() * INV_SHORT_SCALE)
            upPrimed = true
        }
        var h0 = upHist[0]
        var h1 = upHist[1]
        var h2 = upHist[2]
        for (k in 0 until FRAME_16K) {
            val xCurr = in16k[k].toFloat() * INV_SHORT_SCALE
            val base = k * 3
            out48k[base] = h1
            out48k[base + 1] = UP_P1_M1 * h0 + UP_P1_0 * h1 + UP_P1_P1 * h2
            out48k[base + 2] = UP_P1_P1 * h1 + UP_P1_0 * h2 + UP_P1_M1 * xCurr
            h0 = h1
            h1 = h2
            h2 = xCurr
        }
        upHist[0] = h0
        upHist[1] = h1
        upHist[2] = h2
    }

    /**
     * Anti-alias decimates 480 normalized float samples @ 48 kHz (`[-1.0, 1.0]`) back into 160 samples @ 16 kHz ([ShortArray]).
     */
    fun decimate480To160(in48k: FloatArray, out16k: ShortArray) {
        require(in48k.size == FRAME_48K) { "Expected $FRAME_48K 48kHz samples, got ${in48k.size}" }
        require(out16k.size == FRAME_16K) { "Expected $FRAME_16K 16kHz samples, got ${out16k.size}" }
        if (!downPrimed) {
            downHist.fill(in48k[0])
            downPrimed = true
        }
        val d0 = DECIMATE_TAPS[0]
        val d1 = DECIMATE_TAPS[1]
        val d2 = DECIMATE_TAPS[2]
        val d3 = DECIMATE_TAPS[3]
        val d4 = DECIMATE_TAPS[4]
        val d5 = DECIMATE_TAPS[5]
        val d6 = DECIMATE_TAPS[6]
        val d7 = DECIMATE_TAPS[7]
        val d8 = DECIMATE_TAPS[8]

        for (k in 0 until FRAME_16K) {
            val startIdx = k * 3 - 8
            val acc = if (startIdx >= 0) {
                d0 * in48k[startIdx] +
                    d1 * in48k[startIdx + 1] +
                    d2 * in48k[startIdx + 2] +
                    d3 * in48k[startIdx + 3] +
                    d4 * in48k[startIdx + 4] +
                    d5 * in48k[startIdx + 5] +
                    d6 * in48k[startIdx + 6] +
                    d7 * in48k[startIdx + 7] +
                    d8 * in48k[startIdx + 8]
            } else {
                var sum = 0f
                for (t in 0 until 9) {
                    val idx = startIdx + t
                    val s = if (idx < 0) downHist[8 + idx] else in48k[idx]
                    sum += DECIMATE_TAPS[t] * s
                }
                sum
            }
            out16k[k] = (acc * SHORT_SCALE)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        System.arraycopy(in48k, FRAME_48K - 8, downHist, 0, 8)
    }
}

/**
 * Low-latency 16kHz PCM ear-monitor player for the 遥控端 (Remote Controller),
 * equipped with:
 * - Real-time Headphone Gate (AudioDeviceCallback + ACTION_AUDIO_BECOMING_NOISY) to instantly cut off
 *   audio if headphones are unplugged mid-session, preventing acoustic feedback howl;
 * - Optional receiver-side Clear Monitor streaming noise suppression (default OFF), running on a
 *   bounded 64 ms ring buffer and dedicated consumer thread with 16 kHz ↔ 48 kHz (3:1) FIR frames,
 *   never touching sender-side capture or lossless WAV archiving.
 */
class LiveEarMonitorPlayer internal constructor(
    private val context: Context,
    private val denoiserBridge: EarMonitorDenoiserBridge = PlatformEarMonitorDenoiserBridge,
    private val audioWriter: ((ShortArray, Int, Int) -> Unit)? = null,
    private val headphoneChecker: (() -> Boolean)? = null
) {

    constructor(context: Context) : this(
        context = context,
        denoiserBridge = PlatformEarMonitorDenoiserBridge,
        audioWriter = null,
        headphoneChecker = null
    )

    companion object {
        const val MONITOR_SAMPLE_RATE = 16000
        const val DENOISE_SAMPLE_RATE = 48000
        const val FRAME_16K_SAMPLES = 160
        const val FRAME_48K_SAMPLES = 480
        const val RING_CAPACITY_SAMPLES_16K = 1024 // 64 ms @ 16 kHz
        private const val HEADPHONE_POLL_INTERVAL_MS = 1200L

        /**
         * Downsamples an arbitrary PCM frame (e.g. 44.1kHz or 48kHz) to 16kHz mono shorts
         * using box-averaging anti-alias decimation so UDP packets stay compact (~680 bytes/frame).
         */
        fun downsampleTo16kHz(samples: ShortArray, count: Int, sourceRate: Int): ShortArray {
            if (count <= 0) return ShortArray(0)
            if (sourceRate <= MONITOR_SAMPLE_RATE) {
                return samples.copyOf(count)
            }
            val outLen = ((count.toLong() * MONITOR_SAMPLE_RATE) / sourceRate).toInt().coerceAtLeast(1)
            val out = ShortArray(outLen)
            val step = sourceRate.toDouble() / MONITOR_SAMPLE_RATE.toDouble()
            for (i in 0 until outLen) {
                val start = (i * step).toInt().coerceIn(0, count - 1)
                val end = (((i + 1) * step).toInt()).coerceIn(start + 1, count)
                var sum = 0
                for (k in start until end) {
                    sum += samples[k].toInt()
                }
                out[i] = (sum / (end - start)).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            return out
        }

        internal fun isHeadphoneOutputDeviceType(type: Int): Boolean {
            return type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
                type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
    }

    private val _isMonitoringEnabled = MutableStateFlow(false)
    val isMonitoringEnabled = _isMonitoringEnabled.asStateFlow()

    private val _isDenoiseEnabled = MutableStateFlow(false)
    val isDenoiseEnabled = _isDenoiseEnabled.asStateFlow()

    private val _allowSpeakerOverride = MutableStateFlow(false)
    val allowSpeakerOverride = _allowSpeakerOverride.asStateFlow()

    private val _headphoneDetected = MutableStateFlow(false)
    val headphoneDetected = _headphoneDetected.asStateFlow()

    private val _autoMutedOnDisconnectCount = MutableStateFlow(0)
    val autoMutedOnDisconnectCount = _autoMutedOnDisconnectCount.asStateFlow()

    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var lastHeadphoneCheckMs: Long = 0L

    private val trackLock = Any()
    private val guardLock = Any()
    private val workerLock = Any()

    @Volatile
    private var guardsRegistered = false

    private val denoiseHandle = AtomicLong(0L)
    private val workerRunning = AtomicBoolean(false)
    private var denoiseWorker: Thread? = null
    internal val denoiseRing = BoundedPcmRingBuffer(RING_CAPACITY_SAMPLES_16K)
    private val resampler3x = EarMonitorResampler3x()

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshHeadphoneState()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val stillHasHeadphones = refreshHeadphoneState()
            if (!stillHasHeadphones) {
                emergencyMuteIfUnprotected()
            }
        }
    }

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                _headphoneDetected.value = false
                emergencyMuteIfUnprotected()
            }
        }
    }

    fun isDenoiserAvailable(): Boolean {
        return try {
            denoiserBridge.hasDenoiser()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Toggles receiver-side Clear Monitor streaming noise suppression (default OFF).
     * Returns `false` if enabling was requested while the native denoiser is unavailable.
     */
    fun setDenoiseEnabled(enabled: Boolean): Boolean {
        if (!enabled) {
            _isDenoiseEnabled.value = false
            stopDenoiseWorkerAndReleaseHandle()
            return true
        }
        if (!isDenoiserAvailable()) {
            _isDenoiseEnabled.value = false
            return false
        }
        _isDenoiseEnabled.value = true
        if (_isMonitoringEnabled.value) {
            ensureDenoiseWorkerStarted()
        }
        return true
    }

    /**
     * Immediately halts monitoring if headphones disappear and speaker override is not granted.
     * Safe to invoke from main thread, audio thread, or broadcast receiver.
     */
    internal fun emergencyMuteIfUnprotected(): Boolean {
        if (_allowSpeakerOverride.value || !_isMonitoringEnabled.value) return false
        _isMonitoringEnabled.value = false
        _autoMutedOnDisconnectCount.value = _autoMutedOnDisconnectCount.value + 1
        stopTrack()
        return true
    }

    private fun registerDisconnectGuards() {
        if (audioWriter != null) return
        synchronized(guardLock) {
            if (guardsRegistered) return
            try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.registerAudioDeviceCallback(audioDeviceCallback, null)
            } catch (_: Exception) {
            }
            try {
                val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.applicationContext.registerReceiver(
                        becomingNoisyReceiver,
                        filter,
                        Context.RECEIVER_NOT_EXPORTED
                    )
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    context.applicationContext.registerReceiver(becomingNoisyReceiver, filter)
                }
            } catch (_: Exception) {
            }
            guardsRegistered = true
        }
    }

    private fun unregisterDisconnectGuards() {
        synchronized(guardLock) {
            if (!guardsRegistered) return
            try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.unregisterAudioDeviceCallback(audioDeviceCallback)
            } catch (_: Exception) {
            }
            try {
                context.applicationContext.unregisterReceiver(becomingNoisyReceiver)
            } catch (_: Exception) {
            }
            guardsRegistered = false
        }
    }

    fun refreshHeadphoneState(): Boolean {
        val detected = headphoneChecker?.let { checker ->
            try {
                checker()
            } catch (_: Throwable) {
                false
            }
        } ?: try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val devices = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
            devices.any { dev -> isHeadphoneOutputDeviceType(dev.type) }
        } catch (_: Exception) {
            false
        }
        lastHeadphoneCheckMs = System.currentTimeMillis()
        _headphoneDetected.value = detected
        return detected
    }

    /**
     * Enables live ear monitoring. Returns `false` if no headphones are detected and
     * [forceSpeakerOverride] is false (so UI can prompt the investigator first).
     */
    fun setMonitoringEnabled(enabled: Boolean, forceSpeakerOverride: Boolean = false): Boolean {
        if (!enabled) {
            _isMonitoringEnabled.value = false
            stopTrack()
            return true
        }
        val hasHeadphones = refreshHeadphoneState()
        if (!hasHeadphones && !forceSpeakerOverride && !_allowSpeakerOverride.value) {
            return false
        }
        if (forceSpeakerOverride) {
            _allowSpeakerOverride.value = true
        }
        registerDisconnectGuards()
        ensureTrackStarted()
        _isMonitoringEnabled.value = true
        if (_isDenoiseEnabled.value && isDenoiserAvailable()) {
            ensureDenoiseWorkerStarted()
        }
        return true
    }

    private fun ensureTrackStarted() {
        if (audioWriter != null) return
        synchronized(trackLock) {
            if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
                audioTrack?.play()
                return
            }
            try {
                val minBuf = AudioTrack.getMinBufferSize(
                    MONITOR_SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(3200)
                val builder = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(MONITOR_SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                }
                val track = builder.build()
                if (track.state == AudioTrack.STATE_INITIALIZED) {
                    track.play()
                    audioTrack = track
                } else {
                    track.release()
                }
            } catch (_: Exception) {}
        }
    }

    fun feed16kHzPcmFrame(samples16k: ShortArray) {
        if (!_isMonitoringEnabled.value || samples16k.isEmpty()) return
        if (!_allowSpeakerOverride.value) {
            val now = System.currentTimeMillis()
            val needsRecheck = !_headphoneDetected.value || (now - lastHeadphoneCheckMs >= HEADPHONE_POLL_INTERVAL_MS)
            if (needsRecheck && !refreshHeadphoneState()) {
                // Headphone unplugged mid-session: immediately mute to prevent feedback howl
                emergencyMuteIfUnprotected()
                return
            }
        }
        if (_isDenoiseEnabled.value && isDenoiserAvailable()) {
            ensureDenoiseWorkerStarted()
            denoiseRing.write(samples16k, 0, samples16k.size)
            return
        }
        // Passthrough path (zero-copy when Clear Monitor is OFF or native denoiser is unavailable)
        writeOutputSamples(samples16k, 0, samples16k.size)
    }

    private fun writeOutputSamples(samples16k: ShortArray, offset: Int, count: Int) {
        if (count <= 0) return
        val customWriter = audioWriter
        if (customWriter != null) {
            if (!_isMonitoringEnabled.value) return
            try {
                customWriter(samples16k, offset, count)
            } catch (_: Throwable) {
            }
            return
        }
        synchronized(trackLock) {
            if (!_isMonitoringEnabled.value) return
            val track = audioTrack ?: run {
                ensureTrackStarted()
                audioTrack
            } ?: return
            try {
                track.write(samples16k, offset, count)
            } catch (_: Exception) {}
        }
    }

    internal fun currentDenoiseHandleForTest(): Long = denoiseHandle.get()

    internal fun releaseNativeHandleOnce(): Boolean {
        val handle = denoiseHandle.getAndSet(0L)
        if (handle == 0L) return false
        try {
            denoiserBridge.destroyStream48k(handle)
        } catch (_: Throwable) {
        }
        return true
    }

    private fun ensureDenoiseHandle(): Long {
        val existing = denoiseHandle.get()
        if (existing != 0L) return existing
        if (!_isMonitoringEnabled.value || !_isDenoiseEnabled.value || !isDenoiserAvailable()) {
            return 0L
        }
        val created = try {
            denoiserBridge.createStream48k()
        } catch (_: Throwable) {
            0L
        }
        if (created == 0L) return 0L
        if (!denoiseHandle.compareAndSet(0L, created)) {
            val current = denoiseHandle.get()
            try {
                denoiserBridge.destroyStream48k(created)
            } catch (_: Throwable) {
            }
            return current
        }
        if (!workerRunning.get() || !_isMonitoringEnabled.value || !_isDenoiseEnabled.value) {
            releaseNativeHandleOnce()
            return 0L
        }
        return created
    }

    private fun ensureDenoiseWorkerStarted() {
        var previousToJoin: Thread? = null
        synchronized(workerLock) {
            val current = denoiseWorker
            if (current != null && current.isAlive && workerRunning.get()) {
                return
            }
            if (current != null && current.isAlive && !workerRunning.get()) {
                previousToJoin = current
            }
        }
        if (previousToJoin != null && previousToJoin !== Thread.currentThread()) {
            try {
                previousToJoin?.join(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        synchronized(workerLock) {
            val current = denoiseWorker
            if (current != null && current.isAlive && workerRunning.get()) {
                return
            }
            workerRunning.set(true)
            val thread = Thread(::runDenoiseWorkerLoop, "PhonAcq-EarMonitor-Denoise").apply {
                isDaemon = true
                try {
                    priority = Thread.MAX_PRIORITY - 1
                } catch (_: SecurityException) {
                }
            }
            denoiseWorker = thread
            thread.start()
        }
    }

    private fun stopDenoiseWorkerAndReleaseHandle() {
        workerRunning.set(false)
        denoiseRing.clear()
        val toJoin = synchronized(workerLock) {
            val t = denoiseWorker
            if (t != null && t !== Thread.currentThread()) t else null
        }
        if (toJoin != null) {
            try {
                toJoin.join(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        releaseNativeHandleOnce()
        resampler3x.reset()
    }

    private fun runDenoiseWorkerLoop() {
        val frame16k = ShortArray(FRAME_16K_SAMPLES)
        val frame48k = FloatArray(FRAME_48K_SAMPLES)
        val out16k = ShortArray(FRAME_16K_SAMPLES)
        try {
            while (workerRunning.get() && _isMonitoringEnabled.value && _isDenoiseEnabled.value) {
                val readOk = denoiseRing.readBlocking(frame16k, 0, FRAME_16K_SAMPLES) {
                    workerRunning.get() && _isMonitoringEnabled.value && _isDenoiseEnabled.value
                }
                if (!readOk) break

                val handle = ensureDenoiseHandle()
                if (handle != 0L) {
                    resampler3x.upsample160To480(frame16k, frame48k)
                    val denoised48k = try {
                        denoiserBridge.processFrame48k(handle, frame48k)
                    } catch (_: Throwable) {
                        null
                    }
                    if (denoised48k != null && denoised48k.size == FRAME_48K_SAMPLES) {
                        resampler3x.decimate480To160(denoised48k, out16k)
                        writeOutputSamples(out16k, 0, FRAME_16K_SAMPLES)
                        continue
                    }
                }
                writeOutputSamples(frame16k, 0, FRAME_16K_SAMPLES)
            }
        } finally {
            val isCurrentWorker = synchronized(workerLock) {
                if (denoiseWorker === Thread.currentThread()) {
                    denoiseWorker = null
                    true
                } else {
                    false
                }
            }
            if (isCurrentWorker) {
                releaseNativeHandleOnce()
                resampler3x.reset()
            }
        }
    }

    fun stop() {
        _isMonitoringEnabled.value = false
        stopTrack()
    }

    fun stopTrack() {
        unregisterDisconnectGuards()
        stopDenoiseWorkerAndReleaseHandle()
        synchronized(trackLock) {
            try {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.stop()
                audioTrack?.release()
            } catch (_: Exception) {}
            audioTrack = null
        }
    }

    fun release() {
        _isMonitoringEnabled.value = false
        _isDenoiseEnabled.value = false
        stopTrack()
    }
}
