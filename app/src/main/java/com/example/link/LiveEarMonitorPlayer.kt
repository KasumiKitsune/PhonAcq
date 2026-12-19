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
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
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
    private var bufferSampleRate: Int = LiveEarMonitorPlayer.MONITOR_SAMPLE_RATE
    private var formatEpoch: Long = 0L

    fun available(): Int = synchronized(lock) { size }

    fun droppedSamples(): Long = synchronized(lock) { totalDroppedSamples }

    fun currentSampleRate(): Int = synchronized(lock) { bufferSampleRate }

    fun write(
        src: ShortArray,
        offset: Int = 0,
        length: Int = src.size,
        sampleRate: Int = LiveEarMonitorPlayer.MONITOR_SAMPLE_RATE,
        maxBufferedSamples: Int = capacitySamples
    ): Int {
        if (length <= 0 || offset < 0 || offset + length > src.size) return 0
        val effectiveCap = maxBufferedSamples.coerceIn(1, capacitySamples)
        synchronized(lock) {
            if (sampleRate > 0 && sampleRate != bufferSampleRate) {
                readPos = 0
                writePos = 0
                size = 0
                bufferSampleRate = sampleRate
                formatEpoch += 1L
            }
            var dropped = 0
            if (length >= effectiveCap) {
                dropped = size + (length - effectiveCap)
                val keepStart = offset + (length - effectiveCap)
                System.arraycopy(src, keepStart, buffer, 0, effectiveCap)
                readPos = 0
                writePos = effectiveCap % capacitySamples
                size = effectiveCap
            } else {
                val overflow = (size + length) - effectiveCap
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

    fun readAvailableBlocking(
        dst: ShortArray,
        minSamplesToStart: Int = 1,
        expectedSampleRate: Int? = null,
        outSampleRate: IntArray? = null,
        shouldContinue: () -> Boolean
    ): Int {
        if (dst.isEmpty()) return 0
        val required = minSamplesToStart.coerceIn(1, minOf(capacitySamples, dst.size))
        synchronized(lock) {
            if (expectedSampleRate != null && bufferSampleRate != expectedSampleRate) {
                if (outSampleRate != null && outSampleRate.isNotEmpty()) {
                    outSampleRate[0] = bufferSampleRate
                }
                return 0
            }
            val startEpoch = formatEpoch
            while (size < required) {
                if (!shouldContinue()) return 0
                if (formatEpoch != startEpoch) {
                    if (outSampleRate != null && outSampleRate.isNotEmpty()) {
                        outSampleRate[0] = bufferSampleRate
                    }
                    return 0
                }
                try {
                    lock.wait()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return 0
                }
                if (formatEpoch != startEpoch) {
                    if (outSampleRate != null && outSampleRate.isNotEmpty()) {
                        outSampleRate[0] = bufferSampleRate
                    }
                    return 0
                }
            }
            val toRead = minOf(size, dst.size)
            copyOutLocked(dst, 0, toRead)
            if (outSampleRate != null && outSampleRate.isNotEmpty()) {
                outSampleRate[0] = bufferSampleRate
            }
            return toRead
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
            formatEpoch += 1L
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
 * Stateful continuous-phase linear interpolation resampler targeting 16 kHz mono output.
 * Carries fractional phase and trailing sample across consecutive frame boundaries to
 * prevent sample-rate underrun drift and frame-boundary phase discontinuities/clicks.
 */
internal class ContinuousPhaseResampler16k {
    private var phase: Double = 0.0
    private var prevSample: Short = 0
    private var lastSourceRate: Int = 0

    fun reset() {
        phase = 0.0
        prevSample = 0
        lastSourceRate = 0
    }

    fun resampleTo16kHz(samples: ShortArray, count: Int, sourceRate: Int): ShortArray {
        val safeCount = count.coerceAtMost(samples.size)
        if (safeCount <= 0 || sourceRate <= 0) return ShortArray(0)
        if (lastSourceRate != sourceRate) {
            phase = 0.0
            prevSample = 0
            lastSourceRate = sourceRate
        }
        if (sourceRate == LiveEarMonitorPlayer.MONITOR_SAMPLE_RATE) {
            prevSample = samples[safeCount - 1]
            return samples.copyOf(safeCount)
        }

        val step = sourceRate.toDouble() / LiveEarMonitorPlayer.MONITOR_SAMPLE_RATE.toDouble()
        val startPhase = phase.coerceAtLeast(-1.0)
        val maxOut = ceil((safeCount.toDouble() - startPhase) / step).toInt().coerceAtLeast(0) + 1
        val out = ShortArray(maxOut)
        var outIdx = 0
        var k = 0
        val limit = (safeCount - 1).toDouble()
        while (true) {
            val pos = startPhase + k * step
            if (pos >= limit) {
                phase = (pos - safeCount.toDouble()).coerceAtLeast(-1.0)
                break
            }
            val idx0 = floor(pos).toInt()
            val frac = pos - idx0
            val s0 = if (idx0 < 0) prevSample.toDouble() else samples[idx0].toDouble()
            val s1 = if (idx0 + 1 < 0) prevSample.toDouble() else samples[idx0 + 1].toDouble()
            val interp = s0 + frac * (s1 - s0)
            out[outIdx++] = interp.roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            k++
        }
        prevSample = samples[safeCount - 1]
        return if (outIdx == out.size) out else out.copyOf(outIdx)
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
    private val headphoneChecker: (() -> Boolean)? = null,
    lifecycleExecutor: ExecutorService? = null
) {

    constructor(context: Context) : this(
        context = context,
        denoiserBridge = PlatformEarMonitorDenoiserBridge,
        audioWriter = null,
        headphoneChecker = null,
        lifecycleExecutor = null
    )

    private val lifecycleExecutor: ExecutorService =
        lifecycleExecutor ?: createDefaultLifecycleExecutor()
    private val lifecycleEpoch = AtomicLong(0L)
    private val released = AtomicBoolean(false)
    private val denoiseStartScheduled = AtomicBoolean(false)
    private val playbackStartScheduled = AtomicBoolean(false)

    companion object {
        const val MONITOR_SAMPLE_RATE = 16000
        const val DENOISE_SAMPLE_RATE = 48000
        const val FRAME_16K_SAMPLES = 160
        const val FRAME_48K_SAMPLES = 480
        const val RING_CAPACITY_SAMPLES_16K = 1024 // 64 ms @ 16 kHz
        const val RING_CAPACITY_SAMPLES_48K = RING_CAPACITY_SAMPLES_16K * 3 // 64 ms @ 48 kHz
        const val JITTER_PREBUFFER_SAMPLES_16K = FRAME_16K_SAMPLES * 3 // 30 ms (3 frames @ 16 kHz)
        const val JITTER_PREBUFFER_SAMPLES_48K = FRAME_48K_SAMPLES * 3 // 30 ms (3 frames @ 48 kHz)
        private const val UNDERRUN_REPRIME_GAP_NS = 60_000_000L
        private const val ANDROID_THREAD_PRIORITY_URGENT_AUDIO = -19
        private const val DESKTOP_HEADPHONE_FALLBACK_POLL_MS = 2000L
        private const val DENOISE_CREATE_INITIAL_BACKOFF_MS = 200L
        private const val DENOISE_CREATE_MAX_BACKOFF_MS = 5_000L
        private const val DENOISE_CREATE_MAX_CONSECUTIVE_FAILURES = 5
        private const val TRACK_CREATE_INITIAL_BACKOFF_MS = 200L
        private const val TRACK_CREATE_MAX_BACKOFF_MS = 5_000L
        private const val TRACK_CREATE_MAX_CONSECUTIVE_FAILURES = 5

        private val downsamplerLock = Any()
        private val sharedDownsampler = ContinuousPhaseResampler16k()

        private val audioTrackWriteWithModeMethod: Method? by lazy {
            try {
                AudioTrack::class.java.getMethod(
                    "write",
                    ShortArray::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
            } catch (_: Throwable) {
                null
            }
        }

        private val setAndroidThreadPriorityMethod: Method? by lazy {
            try {
                Class.forName("android.os.Process")
                    .getMethod("setThreadPriority", Int::class.javaPrimitiveType)
            } catch (_: Throwable) {
                null
            }
        }

        internal fun applyUrgentAudioThreadPriority() {
            runCatching {
                setAndroidThreadPriorityMethod?.invoke(null, ANDROID_THREAD_PRIORITY_URGENT_AUDIO)
            }
        }

        internal fun float480ToShort480(in48k: FloatArray, out48k: ShortArray) {
            val len = minOf(in48k.size, out48k.size)
            for (i in 0 until len) {
                out48k[i] = (in48k[i] * 32768.0f)
                    .roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            }
        }

        private fun isDesktopRuntime(): Boolean =
            Build.MANUFACTURER.equals("Desktop", ignoreCase = true)

        internal fun resetDownsampler16kHz() {
            synchronized(downsamplerLock) {
                sharedDownsampler.reset()
            }
        }

        /**
         * Resamples an arbitrary PCM frame (e.g. 44.1kHz, 48kHz, or <16kHz) to 16kHz mono shorts
         * using a stateful continuous-phase linear interpolation resampler across frame boundaries.
         */
        fun downsampleTo16kHz(samples: ShortArray, count: Int, sourceRate: Int): ShortArray {
            synchronized(downsamplerLock) {
                return sharedDownsampler.resampleTo16kHz(samples, count, sourceRate)
            }
        }

        private fun createDefaultLifecycleExecutor(): ExecutorService =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "PhonAcq-EarMonitor-Lifecycle").apply {
                    isDaemon = true
                }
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
    private var audioTrackSampleRate: Int = MONITOR_SAMPLE_RATE

    @Volatile
    private var cachedDenoiserAvailable: Boolean? = null

    @Volatile
    private var cachedHeadphoneConnected: Boolean = false

    private val trackLock = Any()
    private val guardLock = Any()
    private val workerLock = Any()
    private val playbackWorkerLock = Any()
    private val nativeHandleLock = Any()

    @Volatile
    private var guardsRegistered = false

    private val fallbackPollGeneration = AtomicLong(0L)
    private var fallbackPollThread: Thread? = null

    private var consecutiveTrackFailures: Int = 0
    private var nextTrackRetryAtNs: Long = 0L
    private var trackCreateCircuitOpen: Boolean = false

    private val denoiseHandle = AtomicLong(0L)
    private var denoiseHandleGeneration: Long = 0L
    private var consecutiveCreateFailures: Int = 0
    private var nextCreateRetryAtNs: Long = 0L
    private var denoiseCreateCircuitOpen: Boolean = false

    private val workerGeneration = AtomicLong(0L)
    private var activeWorkerGeneration: Long = 0L
    private val denoiseWorkerRunning = AtomicBoolean(false)
    private var denoiseWorker: Thread? = null
    internal val denoiseRing = BoundedPcmRingBuffer(RING_CAPACITY_SAMPLES_16K)

    private val playbackGeneration = AtomicLong(0L)
    private var activePlaybackGeneration: Long = 0L
    private val playbackWorkerRunning = AtomicBoolean(false)
    private var playbackWorker: Thread? = null
    private val jitterNeedsReprime = AtomicBoolean(true)
    private val playbackRing = BoundedPcmRingBuffer(RING_CAPACITY_SAMPLES_48K)

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            val nowHasHeadphones = refreshHeadphoneState()
            val addedHeadphone = addedDevices?.any { isHeadphoneOutputDeviceType(it.type) } == true
            if (addedHeadphone || nowHasHeadphones) {
                _allowSpeakerOverride.value = false
            }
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
                cachedHeadphoneConnected = false
                _headphoneDetected.value = false
                emergencyMuteIfUnprotected()
            }
        }
    }

    fun isDenoiserAvailable(): Boolean {
        cachedDenoiserAvailable?.let { return it }
        val available = try {
            denoiserBridge.hasDenoiser()
        } catch (_: Throwable) {
            false
        }
        cachedDenoiserAvailable = available
        return available
    }

    private fun targetOutputSampleRate(): Int =
        if (_isDenoiseEnabled.value && isDenoiserAvailable()) DENOISE_SAMPLE_RATE else MONITOR_SAMPLE_RATE

    private fun submitLifecycleTask(
        allowWhenReleasing: Boolean = false,
        task: () -> Unit
    ): Boolean {
        if (!allowWhenReleasing && released.get()) return false
        if (lifecycleExecutor.isShutdown) return false
        return try {
            lifecycleExecutor.execute(task)
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    internal fun awaitLifecycleTasksForTest(timeoutMs: Long = 2_000L): Boolean {
        if (released.get() || lifecycleExecutor.isShutdown) {
            return try {
                lifecycleExecutor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
        val latch = CountDownLatch(1)
        val submitted = try {
            lifecycleExecutor.execute { latch.countDown() }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
        if (!submitted) {
            return try {
                lifecycleExecutor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun signalDenoiseStopImmediate(): Long {
        denoiseWorkerRunning.set(false)
        denoiseStartScheduled.set(false)
        val stopGen = synchronized(workerLock) {
            val nextGen = workerGeneration.incrementAndGet()
            activeWorkerGeneration = 0L
            nextGen
        }
        denoiseRing.clear()
        return stopGen
    }

    private fun signalPlaybackStopImmediate(): Long {
        playbackWorkerRunning.set(false)
        playbackStartScheduled.set(false)
        jitterNeedsReprime.set(true)
        val stopGen = synchronized(playbackWorkerLock) {
            val nextGen = playbackGeneration.incrementAndGet()
            activePlaybackGeneration = 0L
            nextGen
        }
        playbackRing.clear()
        return stopGen
    }

    private fun scheduleEnsureDenoiseWorkerStarted() {
        if (released.get() || !_isMonitoringEnabled.value || !_isDenoiseEnabled.value) return
        if (!denoiseStartScheduled.compareAndSet(false, true)) return
        val submitted = submitLifecycleTask {
            denoiseStartScheduled.set(false)
            if (released.get() || !_isMonitoringEnabled.value || !_isDenoiseEnabled.value) {
                return@submitLifecycleTask
            }
            ensureDenoiseWorkerStarted()
        }
        if (!submitted) {
            denoiseStartScheduled.set(false)
        }
    }

    private fun scheduleEnsurePlaybackWorkerStarted() {
        if (released.get() || !_isMonitoringEnabled.value || audioWriter != null) return
        if (!playbackStartScheduled.compareAndSet(false, true)) return
        val submitted = submitLifecycleTask {
            playbackStartScheduled.set(false)
            if (released.get() || !_isMonitoringEnabled.value) {
                return@submitLifecycleTask
            }
            ensurePlaybackWorkerStarted()
        }
        if (!submitted) {
            playbackStartScheduled.set(false)
        }
    }

    /**
     * Toggles receiver-side Clear Monitor streaming noise suppression (default OFF).
     * Returns `false` if enabling was requested while the native denoiser is unavailable.
     */
    fun setDenoiseEnabled(enabled: Boolean): Boolean {
        if (!enabled) {
            _isDenoiseEnabled.value = false
            val stopGen = signalDenoiseStopImmediate()
            jitterNeedsReprime.set(true)
            playbackRing.clear()
            submitLifecycleTask {
                stopDenoiseWorkerAndReleaseHandle(minStopGen = stopGen)
            }
            return true
        }
        if (released.get() || !isDenoiserAvailable()) {
            _isDenoiseEnabled.value = false
            return false
        }
        jitterNeedsReprime.set(true)
        playbackRing.clear()
        _isDenoiseEnabled.value = true
        if (_isMonitoringEnabled.value) {
            submitLifecycleTask {
                if (released.get() || !_isMonitoringEnabled.value || !_isDenoiseEnabled.value) {
                    return@submitLifecycleTask
                }
                resetDenoiseFailureBackoff()
                ensureDenoiseWorkerStarted()
            }
        }
        return true
    }

    /**
     * Immediately halts monitoring if headphones disappear and speaker override is not granted.
     * Safe to invoke from main thread, audio thread, or broadcast receiver.
     */
    internal fun emergencyMuteIfUnprotected(): Boolean {
        if (_allowSpeakerOverride.value || !_isMonitoringEnabled.value) return false
        if (!_isMonitoringEnabled.compareAndSet(true, false)) return false
        _autoMutedOnDisconnectCount.value = _autoMutedOnDisconnectCount.value + 1
        stopTrack()
        return true
    }

    private fun registerDisconnectGuards() {
        if (audioWriter != null) return
        synchronized(guardLock) {
            if (guardsRegistered) return
            var callbackRegistered = false
            try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (am != null) {
                    am.registerAudioDeviceCallback(audioDeviceCallback, null)
                    callbackRegistered = true
                }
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
            // Desktop JavaSound does not fire OS output hotplug events via AudioDeviceCallback;
            // keep a low-frequency 2s fallback thread off the live audio hot path when needed.
            if (headphoneChecker == null && (isDesktopRuntime() || !callbackRegistered)) {
                startHeadphoneFallbackPollThreadLocked()
            }
        }
    }

    private fun startHeadphoneFallbackPollThreadLocked() {
        val existing = fallbackPollThread
        if (existing != null && existing.isAlive) return
        val gen = fallbackPollGeneration.incrementAndGet()
        val thread = Thread({
            while (fallbackPollGeneration.get() == gen && guardsRegistered) {
                try {
                    Thread.sleep(DESKTOP_HEADPHONE_FALLBACK_POLL_MS)
                } catch (_: InterruptedException) {
                    break
                }
                if (fallbackPollGeneration.get() != gen || !guardsRegistered) {
                    break
                }
                if (!_isMonitoringEnabled.value) continue
                val hasHeadphones = refreshHeadphoneState()
                if (!hasHeadphones) {
                    emergencyMuteIfUnprotected()
                }
            }
        }, "PhonAcq-EarMonitor-DevicePoll").apply {
            isDaemon = true
        }
        fallbackPollThread = thread
        thread.start()
    }

    private fun unregisterDisconnectGuards() {
        val threadToJoin = synchronized(guardLock) {
            fallbackPollGeneration.incrementAndGet()
            val t = fallbackPollThread
            fallbackPollThread = null
            if (guardsRegistered) {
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
            t
        }
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            threadToJoin.interrupt()
            try {
                threadToJoin.join(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun refreshHeadphoneState(): Boolean {
        val prevDetected = cachedHeadphoneConnected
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
        cachedHeadphoneConnected = detected
        _headphoneDetected.value = detected
        if (detected && !prevDetected) {
            _allowSpeakerOverride.value = false
        }
        return detected
    }

    /**
     * Enables or disables live ear monitoring. Disabling is always non-blocking on the caller
     * thread (state flows and ring buffers are cleared immediately, teardown runs on the serialized
     * lifecycle executor). Enabling runs on the serialized lifecycle executor and returns `false`
     * if no headphones are detected and [forceSpeakerOverride] is false, if initializing the audio
     * output track fails, or if the player was released/superseded.
     */
    fun setMonitoringEnabled(enabled: Boolean, forceSpeakerOverride: Boolean = false): Boolean {
        if (!enabled) {
            _isMonitoringEnabled.value = false
            stopTrack()
            return true
        }
        if (released.get() || lifecycleExecutor.isShutdown) {
            return false
        }
        val startEpoch = lifecycleEpoch.incrementAndGet()
        val future = try {
            lifecycleExecutor.submit<MonitoringStartResult> {
                startMonitoringOnLifecycleExecutor(startEpoch, forceSpeakerOverride)
            }
        } catch (_: RejectedExecutionException) {
            return false
        }
        return try {
            future.get() == MonitoringStartResult.STARTED
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            lifecycleEpoch.compareAndSet(startEpoch, startEpoch + 1L)
            false
        } catch (_: Throwable) {
            false
        }
    }

    enum class MonitoringStartResult {
        STARTED,
        HEADPHONES_REQUIRED,
        FAILED
    }

    /**
     * Suspending version of [setMonitoringEnabled] that offloads headphone detection, disconnect
     * guard registration, `AudioTrack` creation, and worker startup onto the serialized lifecycle
     * executor without blocking the calling dispatcher (e.g. Compose main thread).
     */
    suspend fun setMonitoringEnabledAsync(
        enabled: Boolean,
        forceSpeakerOverride: Boolean = false
    ): Boolean {
        return setMonitoringEnabledWithResultAsync(enabled, forceSpeakerOverride) == MonitoringStartResult.STARTED
    }

    suspend fun setMonitoringEnabledWithResultAsync(
        enabled: Boolean,
        forceSpeakerOverride: Boolean = false
    ): MonitoringStartResult {
        if (!enabled) {
            return if (setMonitoringEnabled(false)) MonitoringStartResult.STARTED else MonitoringStartResult.FAILED
        }
        if (released.get() || lifecycleExecutor.isShutdown) {
            return MonitoringStartResult.FAILED
        }
        val startEpoch = lifecycleEpoch.incrementAndGet()
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                lifecycleEpoch.compareAndSet(startEpoch, startEpoch + 1L)
            }
            val submitted = submitLifecycleTask {
                val result = try {
                    startMonitoringOnLifecycleExecutor(startEpoch, forceSpeakerOverride)
                } catch (_: Throwable) {
                    MonitoringStartResult.FAILED
                }
                if (cont.isActive) {
                    cont.resume(result)
                }
            }
            if (!submitted && cont.isActive) {
                cont.resume(MonitoringStartResult.FAILED)
            }
        }
    }

    private fun isStartupStale(startEpoch: Long): Boolean =
        released.get() || lifecycleEpoch.get() != startEpoch

    private fun startMonitoringOnLifecycleExecutor(
        startEpoch: Long,
        forceSpeakerOverride: Boolean
    ): MonitoringStartResult {
        if (isStartupStale(startEpoch)) return MonitoringStartResult.FAILED
        val hasHeadphones = refreshHeadphoneState()
        if (isStartupStale(startEpoch)) return MonitoringStartResult.FAILED
        if (!hasHeadphones && !forceSpeakerOverride && !_allowSpeakerOverride.value) {
            return MonitoringStartResult.HEADPHONES_REQUIRED
        }
        if (hasHeadphones) {
            _allowSpeakerOverride.value = false
        } else if (forceSpeakerOverride) {
            _allowSpeakerOverride.value = true
        }
        resetTrackFailureBackoff()
        registerDisconnectGuards()
        if (isStartupStale(startEpoch)) {
            _allowSpeakerOverride.value = false
            unregisterDisconnectGuards()
            return MonitoringStartResult.FAILED
        }
        if (!ensureTrackStarted()) {
            _isMonitoringEnabled.value = false
            _allowSpeakerOverride.value = false
            unregisterDisconnectGuards()
            return MonitoringStartResult.FAILED
        }
        val staleAfterStart = isStartupStale(startEpoch)
        val unprotectedAfterStart = !forceSpeakerOverride && !_allowSpeakerOverride.value && !cachedHeadphoneConnected
        if (staleAfterStart || unprotectedAfterStart) {
            _isMonitoringEnabled.value = false
            _allowSpeakerOverride.value = false
            performStopTrackOnLifecycleExecutor()
            return if (!staleAfterStart && unprotectedAfterStart) {
                MonitoringStartResult.HEADPHONES_REQUIRED
            } else {
                MonitoringStartResult.FAILED
            }
        }
        resetDenoiseFailureBackoff()
        _isMonitoringEnabled.value = true
        if (isStartupStale(startEpoch)) {
            _isMonitoringEnabled.value = false
            _allowSpeakerOverride.value = false
            performStopTrackOnLifecycleExecutor()
            return MonitoringStartResult.FAILED
        }
        if (audioWriter == null) {
            ensurePlaybackWorkerStarted()
        }
        if (_isDenoiseEnabled.value && isDenoiserAvailable()) {
            ensureDenoiseWorkerStarted()
        }
        if (isStartupStale(startEpoch)) {
            _isMonitoringEnabled.value = false
            _allowSpeakerOverride.value = false
            performStopTrackOnLifecycleExecutor()
            return MonitoringStartResult.FAILED
        }
        return MonitoringStartResult.STARTED
    }

    private fun resetTrackFailureBackoff() {
        synchronized(trackLock) {
            consecutiveTrackFailures = 0
            nextTrackRetryAtNs = 0L
            trackCreateCircuitOpen = false
        }
    }

    private fun ensureTrackStarted(desiredSampleRate: Int = targetOutputSampleRate()): Boolean {
        if (audioWriter != null) return true
        return synchronized(trackLock) {
            ensureTrackStartedLocked(desiredSampleRate)
        }
    }

    private fun ensureTrackStartedLocked(desiredSampleRate: Int = targetOutputSampleRate()): Boolean {
        if (audioWriter != null) return true
        val existing = audioTrack
        if (existing != null &&
            existing.state == AudioTrack.STATE_INITIALIZED &&
            audioTrackSampleRate == desiredSampleRate
        ) {
            return try {
                existing.play()
                consecutiveTrackFailures = 0
                nextTrackRetryAtNs = 0L
                trackCreateCircuitOpen = false
                true
            } catch (_: Exception) {
                false
            }
        }
        if (existing != null) {
            audioTrack = null
            try { existing.pause() } catch (_: Exception) {}
            try { existing.flush() } catch (_: Exception) {}
            try { existing.stop() } catch (_: Exception) {}
            try { existing.release() } catch (_: Exception) {}
        }
        if (trackCreateCircuitOpen) {
            return false
        }
        val nowNs = System.nanoTime()
        if (consecutiveTrackFailures > 0 && nowNs - nextTrackRetryAtNs < 0L) {
            return false
        }

        var uninitializedTrack: AudioTrack? = null
        val started = try {
            val minBufFloor = (desiredSampleRate * 2 * 40) / 1000 // 40 ms low-latency floor
            val minBuf = AudioTrack.getMinBufferSize(
                desiredSampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(minBufFloor)
            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(desiredSampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, minBufFloor))
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            val track = builder.build()
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track.play()
                audioTrack = track
                audioTrackSampleRate = desiredSampleRate
                true
            } else {
                uninitializedTrack = track
                false
            }
        } catch (_: Exception) {
            false
        } finally {
            if (uninitializedTrack != null) {
                try {
                    uninitializedTrack.release()
                } catch (_: Exception) {
                }
            }
        }

        if (started) {
            consecutiveTrackFailures = 0
            nextTrackRetryAtNs = 0L
            trackCreateCircuitOpen = false
            return true
        }

        consecutiveTrackFailures += 1
        if (consecutiveTrackFailures >= TRACK_CREATE_MAX_CONSECUTIVE_FAILURES) {
            trackCreateCircuitOpen = true
        } else {
            val shift = (consecutiveTrackFailures - 1).coerceAtMost(10)
            val backoffMs = (TRACK_CREATE_INITIAL_BACKOFF_MS shl shift)
                .coerceAtMost(TRACK_CREATE_MAX_BACKOFF_MS)
            nextTrackRetryAtNs = nowNs + backoffMs * 1_000_000L
        }
        return false
    }

    fun feed16kHzPcmFrame(samples16k: ShortArray) {
        if (!_isMonitoringEnabled.value || samples16k.isEmpty()) return
        if (!_allowSpeakerOverride.value) {
            val hasHeadphones = if (headphoneChecker != null) {
                refreshHeadphoneState()
            } else {
                cachedHeadphoneConnected
            }
            if (!hasHeadphones) {
                // Headphone unplugged mid-session: immediately mute to prevent feedback howl
                emergencyMuteIfUnprotected()
                return
            }
        }
        if (_isDenoiseEnabled.value && isDenoiserAvailable()) {
            if (!denoiseWorkerRunning.get()) {
                scheduleEnsureDenoiseWorkerStarted()
            }
            denoiseRing.write(samples16k, 0, samples16k.size)
            return
        }
        // Passthrough path: synchronous for unit-test audioWriter, non-blocking ring queue for AudioTrack
        writeOutputSamples(samples16k, 0, samples16k.size, MONITOR_SAMPLE_RATE)
    }

    private fun writeOutputSamples(
        samples: ShortArray,
        offset: Int,
        count: Int,
        sampleRate: Int = MONITOR_SAMPLE_RATE
    ) {
        if (count <= 0) return
        val customWriter = audioWriter
        if (customWriter != null) {
            if (!_isMonitoringEnabled.value) return
            try {
                customWriter(samples, offset, count)
            } catch (_: Throwable) {
            }
            return
        }
        if (!_isMonitoringEnabled.value) return
        if (playbackRing.currentSampleRate() != sampleRate) {
            jitterNeedsReprime.set(true)
        }
        if (!playbackWorkerRunning.get()) {
            scheduleEnsurePlaybackWorkerStarted()
        }
        val maxBuffered = if (sampleRate == DENOISE_SAMPLE_RATE) {
            RING_CAPACITY_SAMPLES_48K
        } else {
            RING_CAPACITY_SAMPLES_16K
        }
        playbackRing.write(
            src = samples,
            offset = offset,
            length = count,
            sampleRate = sampleRate,
            maxBufferedSamples = maxBuffered
        )
    }

    private fun writeSamplesNonBlockingOrBlocking(
        track: AudioTrack,
        samples: ShortArray,
        offset: Int,
        count: Int
    ): Int {
        val nonBlockingWrite = audioTrackWriteWithModeMethod
        if (nonBlockingWrite != null) {
            return try {
                (nonBlockingWrite.invoke(
                    track,
                    samples,
                    offset,
                    count,
                    AudioTrack.WRITE_NON_BLOCKING
                ) as? Int) ?: -1
            } catch (_: Throwable) {
                -1
            }
        }
        return try {
            track.write(samples, offset, count)
        } catch (_: Throwable) {
            -1
        }
    }

    private fun writeToAudioTrack(
        myGen: Long,
        samples: ShortArray,
        offset: Int,
        count: Int,
        sampleRate: Int
    ) {
        if (count <= 0 || playbackGeneration.get() != myGen || !_isMonitoringEnabled.value) return
        val track = synchronized(trackLock) {
            if (playbackGeneration.get() != myGen || !_isMonitoringEnabled.value) return
            val existing = audioTrack
            if (existing != null &&
                existing.state == AudioTrack.STATE_INITIALIZED &&
                audioTrackSampleRate == sampleRate
            ) {
                existing
            } else {
                ensureTrackStartedLocked(sampleRate)
                audioTrack
            }
        } ?: return

        if (playbackGeneration.get() != myGen || !_isMonitoringEnabled.value) return

        // Never hold trackLock across AudioTrack.write so stopTrack() / UI thread never stalls.
        val written = writeSamplesNonBlockingOrBlocking(track, samples, offset, count)
        if (written < 0) {
            synchronized(trackLock) {
                if (audioTrack === track) {
                    audioTrack = null
                    try { track.pause() } catch (_: Exception) {}
                    try { track.flush() } catch (_: Exception) {}
                    try { track.stop() } catch (_: Exception) {}
                    try { track.release() } catch (_: Exception) {}
                }
            }
        }
    }

    private fun ensurePlaybackWorkerStarted() {
        if (!_isMonitoringEnabled.value || audioWriter != null) return
        var previousToJoin: Thread? = null
        synchronized(playbackWorkerLock) {
            val current = playbackWorker
            val currentGen = playbackGeneration.get()
            if (current != null && current.isAlive && activePlaybackGeneration != 0L && currentGen == activePlaybackGeneration) {
                return
            }
            if (current != null && current.isAlive) {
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
        synchronized(playbackWorkerLock) {
            if (!_isMonitoringEnabled.value || audioWriter != null) return
            val current = playbackWorker
            val currentGen = playbackGeneration.get()
            if (current != null && current.isAlive && activePlaybackGeneration != 0L && currentGen == activePlaybackGeneration) {
                return
            }
            val myGen = playbackGeneration.incrementAndGet()
            activePlaybackGeneration = myGen
            val thread = Thread({ runPlaybackWorkerLoop(myGen) }, "PhonAcq-EarMonitor-Playback").apply {
                isDaemon = true
                try {
                    priority = Thread.MAX_PRIORITY - 1
                } catch (_: SecurityException) {
                }
            }
            playbackWorker = thread
            thread.start()
        }
    }

    private fun wakeAudioTrackAndSignalPlaybackStop() {
        playbackWorkerRunning.set(false)
        jitterNeedsReprime.set(true)
        synchronized(playbackWorkerLock) {
            playbackGeneration.incrementAndGet()
            activePlaybackGeneration = 0L
        }
        playbackRing.clear()
        // Wake any blocking write() without acquiring trackLock so stopTrack() never stalls.
        val trackToWake = audioTrack
        if (trackToWake != null) {
            try { trackToWake.pause() } catch (_: Exception) {}
            try { trackToWake.flush() } catch (_: Exception) {}
            try { trackToWake.stop() } catch (_: Exception) {}
        }
    }

    private fun stopPlaybackWorker() {
        playbackWorkerRunning.set(false)
        jitterNeedsReprime.set(true)
        val toJoin = synchronized(playbackWorkerLock) {
            playbackGeneration.incrementAndGet()
            activePlaybackGeneration = 0L
            val t = playbackWorker
            if (t != null && t !== Thread.currentThread()) t else null
        }
        playbackRing.clear()
        val trackToWake = audioTrack
        if (trackToWake != null) {
            try { trackToWake.pause() } catch (_: Exception) {}
            try { trackToWake.flush() } catch (_: Exception) {}
            try { trackToWake.stop() } catch (_: Exception) {}
        }
        if (toJoin != null) {
            try {
                toJoin.join(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun runPlaybackWorkerLoop(myGen: Long) {
        applyUrgentAudioThreadPriority()
        playbackWorkerRunning.set(true)
        val chunk = ShortArray(RING_CAPACITY_SAMPLES_48K)
        val readSampleRate = IntArray(1)
        var lastWriteEndNs = 0L
        var lastPlayedSampleRate = 0
        try {
            while (playbackGeneration.get() == myGen && _isMonitoringEnabled.value) {
                if (lastWriteEndNs != 0L && playbackRing.available() == 0) {
                    if (System.nanoTime() - lastWriteEndNs > UNDERRUN_REPRIME_GAP_NS) {
                        jitterNeedsReprime.set(true)
                    }
                }
                val rateBeforeRead = playbackRing.currentSampleRate()
                if (lastPlayedSampleRate != 0 && rateBeforeRead != lastPlayedSampleRate) {
                    jitterNeedsReprime.set(true)
                }
                val needReprime = jitterNeedsReprime.get()
                val minStart = if (needReprime) {
                    if (rateBeforeRead == DENOISE_SAMPLE_RATE) {
                        JITTER_PREBUFFER_SAMPLES_48K
                    } else {
                        JITTER_PREBUFFER_SAMPLES_16K
                    }
                } else {
                    1
                }
                val count = playbackRing.readAvailableBlocking(
                    dst = chunk,
                    minSamplesToStart = minStart,
                    expectedSampleRate = rateBeforeRead,
                    outSampleRate = readSampleRate
                ) {
                    playbackGeneration.get() == myGen && _isMonitoringEnabled.value
                }
                if (count <= 0) {
                    if (playbackGeneration.get() != myGen || !_isMonitoringEnabled.value || Thread.currentThread().isInterrupted) {
                        break
                    }
                    continue
                }
                if (playbackGeneration.get() != myGen || !_isMonitoringEnabled.value) break
                if (needReprime) {
                    jitterNeedsReprime.set(false)
                }
                val chunkSampleRate = readSampleRate[0]
                writeToAudioTrack(myGen, chunk, 0, count, chunkSampleRate)
                lastPlayedSampleRate = chunkSampleRate
                lastWriteEndNs = System.nanoTime()
            }
        } finally {
            synchronized(playbackWorkerLock) {
                if (playbackWorker === Thread.currentThread()) {
                    playbackWorker = null
                }
                if (activePlaybackGeneration == myGen) {
                    activePlaybackGeneration = 0L
                    playbackWorkerRunning.set(false)
                }
            }
        }
    }

    internal fun currentDenoiseHandleForTest(): Long = synchronized(nativeHandleLock) {
        denoiseHandle.get()
    }

    private fun resetDenoiseFailureBackoff() {
        synchronized(nativeHandleLock) {
            consecutiveCreateFailures = 0
            nextCreateRetryAtNs = 0L
            denoiseCreateCircuitOpen = false
        }
    }

    internal fun releaseNativeHandleOnce(): Boolean {
        return synchronized(nativeHandleLock) {
            val handle = denoiseHandle.getAndSet(0L)
            denoiseHandleGeneration = 0L
            if (handle <= 0L) return@synchronized false
            try {
                denoiserBridge.destroyStream48k(handle)
            } catch (_: Throwable) {
            }
            true
        }
    }

    private fun releaseNativeHandleUpToGeneration(maxGen: Long): Boolean {
        return synchronized(nativeHandleLock) {
            val current = denoiseHandle.get()
            if (current <= 0L) {
                denoiseHandleGeneration = 0L
                return@synchronized false
            }
            if (denoiseHandleGeneration > maxGen) {
                return@synchronized false
            }
            val handle = denoiseHandle.getAndSet(0L)
            denoiseHandleGeneration = 0L
            if (handle <= 0L) return@synchronized false
            try {
                denoiserBridge.destroyStream48k(handle)
            } catch (_: Throwable) {
            }
            true
        }
    }

    private fun ensureDenoiseHandleLocked(myGen: Long): Long {
        if (workerGeneration.get() != myGen || !_isMonitoringEnabled.value || !_isDenoiseEnabled.value) {
            return 0L
        }
        val existing = denoiseHandle.get()
        if (existing > 0L) {
            if (denoiseHandleGeneration == myGen) {
                return existing
            }
            // Destroy stale handle from a previous worker generation before creating a fresh stream.
            denoiseHandle.set(0L)
            denoiseHandleGeneration = 0L
            try {
                denoiserBridge.destroyStream48k(existing)
            } catch (_: Throwable) {
            }
        }
        if (!isDenoiserAvailable() || denoiseCreateCircuitOpen) {
            return 0L
        }
        val nowNs = System.nanoTime()
        if (consecutiveCreateFailures > 0 && nowNs - nextCreateRetryAtNs < 0L) {
            return 0L
        }
        val created = try {
            denoiserBridge.createStream48k()
        } catch (_: Throwable) {
            0L
        }
        if (created <= 0L) {
            consecutiveCreateFailures += 1
            if (consecutiveCreateFailures >= DENOISE_CREATE_MAX_CONSECUTIVE_FAILURES) {
                denoiseCreateCircuitOpen = true
            } else {
                val shift = (consecutiveCreateFailures - 1).coerceAtMost(10)
                val backoffMs = (DENOISE_CREATE_INITIAL_BACKOFF_MS shl shift)
                    .coerceAtMost(DENOISE_CREATE_MAX_BACKOFF_MS)
                nextCreateRetryAtNs = nowNs + backoffMs * 1_000_000L
            }
            return 0L
        }
        consecutiveCreateFailures = 0
        nextCreateRetryAtNs = 0L
        denoiseCreateCircuitOpen = false

        if (workerGeneration.get() != myGen || !_isMonitoringEnabled.value || !_isDenoiseEnabled.value) {
            try {
                denoiserBridge.destroyStream48k(created)
            } catch (_: Throwable) {
            }
            return 0L
        }
        denoiseHandle.set(created)
        denoiseHandleGeneration = myGen
        return created
    }

    private fun processFrameWithNativeLock(
        myGen: Long,
        frame16k: ShortArray,
        frame48k: FloatArray,
        resampler3x: EarMonitorResampler3x
    ): FloatArray? {
        return synchronized(nativeHandleLock) {
            if (workerGeneration.get() != myGen || !_isMonitoringEnabled.value || !_isDenoiseEnabled.value) {
                return@synchronized null
            }
            val handle = ensureDenoiseHandleLocked(myGen)
            if (handle <= 0L) {
                return@synchronized null
            }
            resampler3x.upsample160To480(frame16k, frame48k)
            try {
                denoiserBridge.processFrame48k(handle, frame48k)
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun ensureDenoiseWorkerStarted() {
        if (!_isMonitoringEnabled.value || !_isDenoiseEnabled.value) return
        var previousToJoin: Thread? = null
        synchronized(workerLock) {
            val current = denoiseWorker
            val currentGen = workerGeneration.get()
            if (current != null && current.isAlive && activeWorkerGeneration != 0L && currentGen == activeWorkerGeneration) {
                return
            }
            if (current != null && current.isAlive) {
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
            if (!_isMonitoringEnabled.value || !_isDenoiseEnabled.value) {
                return
            }
            val current = denoiseWorker
            val currentGen = workerGeneration.get()
            if (current != null && current.isAlive && activeWorkerGeneration != 0L && currentGen == activeWorkerGeneration) {
                return
            }
            val myGen = workerGeneration.incrementAndGet()
            activeWorkerGeneration = myGen
            val thread = Thread({ runDenoiseWorkerLoop(myGen) }, "PhonAcq-EarMonitor-Denoise").apply {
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

    private fun stopDenoiseWorkerAndReleaseHandle(
        minStopGen: Long = 0L,
        beforeJoin: (() -> Unit)? = null
    ) {
        denoiseWorkerRunning.set(false)
        var stopGen = minStopGen
        val toJoin = synchronized(workerLock) {
            val currentGen = workerGeneration.get()
            stopGen = if (currentGen > stopGen) currentGen else workerGeneration.incrementAndGet()
            activeWorkerGeneration = 0L
            val t = denoiseWorker
            if (t != null && t !== Thread.currentThread()) t else null
        }
        denoiseRing.clear()
        beforeJoin?.invoke()
        if (toJoin != null) {
            try {
                toJoin.join(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        releaseNativeHandleUpToGeneration(stopGen)
    }

    private fun runDenoiseWorkerLoop(myGen: Long) {
        applyUrgentAudioThreadPriority()
        denoiseWorkerRunning.set(true)
        val resampler3x = EarMonitorResampler3x()
        val frame16k = ShortArray(FRAME_16K_SAMPLES)
        val frame48k = FloatArray(FRAME_48K_SAMPLES)
        val out48k = ShortArray(FRAME_48K_SAMPLES)
        try {
            while (workerGeneration.get() == myGen && _isMonitoringEnabled.value && _isDenoiseEnabled.value) {
                val readOk = denoiseRing.readBlocking(frame16k, 0, FRAME_16K_SAMPLES) {
                    workerGeneration.get() == myGen && _isMonitoringEnabled.value && _isDenoiseEnabled.value
                }
                if (!readOk) break

                val denoised48k = processFrameWithNativeLock(myGen, frame16k, frame48k, resampler3x)
                if (workerGeneration.get() != myGen || !_isMonitoringEnabled.value || !_isDenoiseEnabled.value) {
                    break
                }
                if (denoised48k != null && denoised48k.size == FRAME_48K_SAMPLES) {
                    // Direct 48 kHz output eliminates redundant 48k -> 16k decimation and AudioFlinger upsampling.
                    float480ToShort480(denoised48k, out48k)
                    writeOutputSamples(out48k, 0, FRAME_48K_SAMPLES, DENOISE_SAMPLE_RATE)
                    continue
                }
                resampler3x.reset()
                writeOutputSamples(frame16k, 0, FRAME_16K_SAMPLES, MONITOR_SAMPLE_RATE)
            }
        } finally {
            synchronized(workerLock) {
                if (denoiseWorker === Thread.currentThread()) {
                    denoiseWorker = null
                }
                if (activeWorkerGeneration == myGen) {
                    activeWorkerGeneration = 0L
                    denoiseWorkerRunning.set(false)
                }
            }
            releaseNativeHandleUpToGeneration(myGen)
        }
    }

    fun stop() {
        _isMonitoringEnabled.value = false
        _allowSpeakerOverride.value = false
        stopTrack()
    }

    fun stopTrack() {
        lifecycleEpoch.incrementAndGet()
        _allowSpeakerOverride.value = false
        val denoiseStopGen = signalDenoiseStopImmediate()
        signalPlaybackStopImmediate()
        submitLifecycleTask {
            performStopTrackOnLifecycleExecutor(denoiseStopGen)
        }
    }

    private fun performStopTrackOnLifecycleExecutor(denoiseStopGen: Long = 0L) {
        unregisterDisconnectGuards()
        stopDenoiseWorkerAndReleaseHandle(
            minStopGen = denoiseStopGen,
            beforeJoin = {
                wakeAudioTrackAndSignalPlaybackStop()
            }
        )
        stopPlaybackWorker()
        synchronized(trackLock) {
            val track = audioTrack
            audioTrack = null
            if (track != null) {
                try {
                    track.pause()
                } catch (_: Exception) {}
                try {
                    track.flush()
                } catch (_: Exception) {}
                try {
                    track.stop()
                } catch (_: Exception) {}
                try {
                    track.release()
                } catch (_: Exception) {}
            }
        }
    }

    fun release() {
        val firstRelease = released.compareAndSet(false, true)
        lifecycleEpoch.incrementAndGet()
        _isMonitoringEnabled.value = false
        _isDenoiseEnabled.value = false
        _allowSpeakerOverride.value = false
        val denoiseStopGen = signalDenoiseStopImmediate()
        signalPlaybackStopImmediate()
        if (firstRelease) {
            submitLifecycleTask(allowWhenReleasing = true) {
                performStopTrackOnLifecycleExecutor(denoiseStopGen)
            }
            lifecycleExecutor.shutdown()
        }
    }
}
